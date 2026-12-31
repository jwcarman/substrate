/*
 * Copyright © 2026 James Carman
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.jwcarman.substrate.core.journal;

import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import org.jwcarman.substrate.core.notifier.Notifier;
import org.jwcarman.substrate.core.subscription.Handoff;
import org.jwcarman.substrate.core.subscription.ReaderTimings;
import org.jwcarman.substrate.core.subscription.SharedReader;
import org.jwcarman.substrate.core.subscription.SharedReaders;
import org.jwcarman.substrate.journal.JournalExpiredException;

/**
 * Reads one journal for all of its subscribers on this node, and keeps what it read last, so that
 * each of them can take it at its own pace.
 *
 * <p>A member that joined during the pass that found the journal's end sees {@link Look.GivenUp},
 * and joins again.
 */
final class JournalReader extends SharedReader<JournalReader.Member> {

  /** How much of a journal is kept in memory, except that the newest entry always is. */
  private static final long MAX_BYTES = 1024L * 1024;

  /** What a member finds at its position. */
  sealed interface Look {

    /** These come next. */
    record Entries(List<RawJournalEntry> entries) implements Look {}

    /** Nothing yet: wait. */
    record CaughtUp() implements Look {}

    /** The reader can't tell: read the backend from your own position. */
    record Elsewhere() implements Look {}

    /**
     * Nothing will be appended any more.
     *
     * @param caughtUp whether the member has everything; if not, it has to read to the end first
     */
    record Completed(boolean caughtUp) implements Look {}

    /** The reader ended without a word on this member: join again. */
    record GivenUp() implements Look {}
  }

  private final JournalRef journal;
  private final JournalSpi spi;
  private final ReaderTimings timings;

  // All guarded by the lock.
  private JournalRun run;
  private boolean completed;
  private long publications;

  /** What {@link #publications} was before a pass that a notice led to, or -1 for other passes. */
  private long publicationsBeforeNotice = -1;

  /** Where the last read began. Used by the reader's thread only. */
  private String lastReadFrom;

  JournalReader(
      JournalRef journal,
      JournalSpi spi,
      Notifier notifier,
      ReaderTimings timings,
      SharedReaders<Member, JournalReader> registry) {
    super("journal", journal.channel(), timings, registry, notifier::subscribeToJournal);
    this.journal = journal;
    this.spi = spi;
    this.timings = timings;
  }

  Member newMember(Handoff<?> handoff) {
    return new Member(handoff);
  }

  /** One subscriber's place at the reader. */
  final class Member extends SharedReader.Member {

    private final Condition news = lock().newCondition();

    // All guarded by the lock.
    private boolean givenUp;
    private boolean ended;
    private boolean woken;

    private Member(Handoff<?> handoff) {
      super(JournalReader.this, handoff, System.nanoTime());
    }

    @Override
    protected void giveUp() {
      whileLocked(() -> {
        givenUp = true;
        news.signalAll();
      });
    }

    @Override
    protected void onEndedLocked() {
      ended = true;
      news.signalAll();
    }

    /** Counts what the reader has published, for {@link #await}. Take it before looking. */
    long publications() {
      return locked(() -> publications);
    }

    /** Returns what there is after the given position. */
    Look look(String position) {
      return locked(() -> lookLocked(position));
    }

    private Look lookLocked(String position) {
      if (givenUp) {
        return new Look.GivenUp();
      }
      Optional<List<RawJournalEntry>> next = run == null ? Optional.empty() : run.after(position);
      if (next.isPresent() && !next.get().isEmpty()) {
        return new Look.Entries(next.get());
      }
      if (completed) {
        return new Look.Completed(next.isPresent());
      }
      return next.isPresent() ? new Look.CaughtUp() : new Look.Elsewhere();
    }

    /**
     * Offers the position of a member that has read everything there is, for the reader to start
     * at. If it started further on, with nothing read since, it moves back to this position: a
     * member ahead of the journal must not keep the others from sharing the reader.
     *
     * @return whether the reader now starts there
     */
    boolean seed(String position) {
      Comparator<String> order = spi.idOrder();
      return locked(() -> {
        if (isClosedLocked() || (run != null && !run.startEarlier(position))) {
          return false;
        }
        if (run == null) {
          run = new JournalRun(position, order, timings.keepFor(), MAX_BYTES);
        }
        noticeLocked();
        // Those who looked before must look again, rather than wait out their interval.
        publishedLocked();
        return true;
      });
    }

    /** Waits until something was published after {@code seen}, an end, a wake, or the time. */
    void await(long seen, Duration atMost) throws InterruptedException {
      long left = TimeUnit.NANOSECONDS.convert(atMost);
      lock().lockInterruptibly();
      try {
        while (publications == seen && !completed && !givenUp && !ended && !woken && left > 0) {
          left = news.awaitNanos(left);
        }
      } finally {
        lock().unlock();
      }
    }

    /** Waits until the reader has ended this member's subscription, a wake, or the time. */
    void awaitEnd(Duration atMost) throws InterruptedException {
      long left = atMost.toNanos();
      lock().lockInterruptibly();
      try {
        while (!ended && !woken && left > 0) {
          left = news.awaitNanos(left);
        }
      } finally {
        lock().unlock();
      }
    }

    /** Ends this member's wait, now or as soon as it begins one. */
    void wake() {
      whileLocked(() -> {
        woken = true;
        news.signalAll();
      });
    }
  }

  /** The ID of the newest entry this reader holds, if there is one. */
  Optional<String> newest() {
    return locked(() -> run == null ? Optional.empty() : run.newest());
  }

  /** Until a member has read everything there is, nobody knows where to start. */
  @Override
  protected boolean isReadyLocked() {
    return run != null;
  }

  @Override
  protected OptionalLong nanosUntilUpkeepLocked(long nowNanos) {
    return run.nanosUntilTrim(nowNanos);
  }

  @Override
  protected void upkeepLocked(long nowNanos) {
    if (run != null) {
      run.trim(nowNanos);
    }
  }

  @Override
  protected void onPassLocked(boolean noticed) {
    publicationsBeforeNotice = noticed ? publications : -1;
  }

  @Override
  protected void onSuccessLocked() {
    if (publications == publicationsBeforeNotice) {
      // Something changed that isn't after the run's position. Members that read for themselves are
      // behind it, so they have to look.
      publishedLocked();
    }
  }

  @Override
  protected boolean read(long pass) throws InterruptedException {
    try {
      return !readToTheEnd() || !complete(pass);
    } catch (JournalExpiredException _) {
      expire(pass);
      return false;
    }
  }

  /** Publishes what is new, and returns whether that is all there will ever be. */
  private boolean readToTheEnd() {
    // A backend may return only part of what there is. More than one entry means there may be more,
    // so read on at once; a single entry is the usual case, and is not worth a second read.
    while (readAndPublish() > 1 && !isClosed()) {
      // keep reading
    }
    if (!spi.isComplete(journal)) {
      return false;
    }
    // Nothing can be appended any more, so the first empty read is the end of the journal.
    while (readAndPublish() > 0 && !isClosed()) {
      // keep reading
    }
    return true;
  }

  private boolean isClosed() {
    return locked(this::isClosedLocked);
  }

  private int readAndPublish() {
    while (true) {
      String position = locked(run::position);
      List<RawJournalEntry> batch = JournalReads.after(spi, journal, position);
      boolean fits =
          locked(() -> {
            if (!Objects.equals(run.position(), position)) {
              return false; // The start moved back during the read, so this may not come next.
            }
            if (!batch.isEmpty()) {
              run.add(batch, System.nanoTime());
              publishedLocked();
            }
            return true;
          });
      if (fits) {
        lastReadFrom = position;
        return batch.size();
      }
    }
  }

  /** Ends the reader of a completed journal, unless its start has moved back since it last read. */
  private boolean complete(long pass) {
    if (!closeIf(() -> Objects.equals(run.position(), lastReadFrom))) {
      return false;
    }
    // First, so that none of them takes this end for its own.
    giveUpOnLate(pass);
    whileLocked(() -> {
      completed = true;
      publishedLocked();
    });
    return true;
  }

  private void publishedLocked() {
    publications++;
    membersLocked().forEach(member -> member.news.signalAll());
  }
}
