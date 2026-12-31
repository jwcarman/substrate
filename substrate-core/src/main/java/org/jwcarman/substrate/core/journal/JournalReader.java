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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jwcarman.substrate.core.notifier.Notification;
import org.jwcarman.substrate.core.notifier.Notifier;
import org.jwcarman.substrate.core.notifier.NotifierSubscription;
import org.jwcarman.substrate.core.subscription.Handoff;
import org.jwcarman.substrate.core.subscription.Outage;
import org.jwcarman.substrate.journal.JournalExpiredException;

/**
 * Reads one journal for all of its subscribers on this node, and keeps what it read last, so that
 * each of them can take it at its own pace.
 *
 * <p>Two rules keep subscribers from being told of an end that isn't theirs, such as that of a
 * journal which was deleted and created again:
 *
 * <ul>
 *   <li>A reader gives up its key before it ends anybody. Whoever joins after that gets a new one.
 *   <li>What a pass over the backend finds applies only to the members that joined before the pass
 *       began. The others see {@link Look.GivenUp} and join again.
 * </ul>
 *
 * <p>No backend, notifier or handoff is called while {@link #lock} is held.
 */
final class JournalReader {

  private static final Log log = LogFactory.getLog(JournalReader.class);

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

  private final String key;
  private final JournalSpi spi;
  private final Notifier notifier;
  private final ReaderTimings timings;
  private final JournalReaders registry;

  private final Lock lock = new ReentrantLock();
  private final Condition work = lock.newCondition();

  // All guarded by lock.
  private final Set<Member> members = new LinkedHashSet<>();
  private final Outage outage;
  private NotifierSubscription subscription;
  private JournalRun run;
  private boolean started;
  private boolean closed;
  private boolean completed;
  private boolean deleted;
  private boolean noticed;
  private boolean retryNow;
  private long nextReadAt;
  private long passes;
  private long publications;

  /** What {@link #publications} was before a pass that a notice led to, or -1 for other passes. */
  private long publicationsBeforeNotice = -1;

  /** Where the last read began. Used by the reader's thread only. */
  private String lastReadFrom;

  JournalReader(
      String key,
      JournalSpi spi,
      Notifier notifier,
      ReaderTimings timings,
      JournalReaders registry) {
    this.key = key;
    this.spi = spi;
    this.notifier = notifier;
    this.timings = timings;
    this.registry = registry;
    this.outage = new Outage(timings.errorAfter());
  }

  /** One subscriber's place at the reader. */
  final class Member {

    private final Condition news = lock.newCondition();
    private final Handoff<?> handoff;
    private final long joinedAt;
    private final long registeredAtNanos;

    // All guarded by lock.
    private boolean givenUp;
    private boolean ended;
    private boolean woken;

    private Member(Handoff<?> handoff) {
      this.handoff = handoff;
      this.joinedAt = passes;
      this.registeredAtNanos = System.nanoTime();
    }

    JournalReader reader() {
      return JournalReader.this;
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
      Comparator<String> order = spi.idOrder().orElse(null);
      return locked(() -> {
        if (closed || (run != null && !run.startEarlier(position))) {
          return false;
        }
        if (run == null) {
          run = new JournalRun(position, order, timings.keepFor(), MAX_BYTES);
        }
        noticed = true;
        work.signal();
        // Those who looked before must look again, rather than wait out their interval.
        publishedLocked();
        return true;
      });
    }

    /** Waits until something was published after {@code seen}, an end, a wake, or the time. */
    void await(long seen, Duration atMost) throws InterruptedException {
      long left = TimeUnit.NANOSECONDS.convert(atMost);
      lock.lockInterruptibly();
      try {
        while (publications == seen && !completed && !givenUp && !ended && !woken && left > 0) {
          left = news.awaitNanos(left);
        }
      } finally {
        lock.unlock();
      }
    }

    /** Waits until the reader has ended this member's subscription, a wake, or the time. */
    void awaitEnd(Duration atMost) throws InterruptedException {
      long left = atMost.toNanos();
      lock.lockInterruptibly();
      try {
        while (!ended && !woken && left > 0) {
          left = news.awaitNanos(left);
        }
      } finally {
        lock.unlock();
      }
    }

    /** Ends this member's wait, now or as soon as it begins one. */
    void wake() {
      locked(() -> {
        woken = true;
        news.signalAll();
        return null;
      });
    }

    /** Leaves the reader, which ends with its last member. May be called more than once. */
    void leave() {
      boolean last =
          locked(() -> {
            boolean emptied = members.remove(this) && members.isEmpty();
            if (emptied) {
              closed = true;
              work.signal();
            }
            return emptied;
          });
      if (last) {
        release();
      }
    }

    private void end(Consumer<Handoff<?>> how) {
      how.accept(handoff);
      locked(() -> {
        ended = true;
        news.signalAll();
        return null;
      });
    }
  }

  private interface Guarded<T> {
    T get();
  }

  private <T> T locked(Guarded<T> action) {
    lock.lock();
    try {
      return action.get();
    } finally {
      lock.unlock();
    }
  }

  /** The ID of the newest entry this reader holds, if there is one. */
  Optional<String> newest() {
    return locked(() -> run == null ? Optional.empty() : run.newest());
  }

  /** Adds a member, unless this reader has given up its key. */
  boolean tryAdd(Handoff<?> handoff, AtomicReference<Member> joined) {
    return locked(() -> {
      if (closed) {
        return false;
      }
      Member member = new Member(handoff);
      members.add(member);
      joined.set(member);
      if (outage.isOngoing()) {
        retryNow = true;
        work.signal();
      }
      return true;
    });
  }

  /** Subscribes to the notifier and starts reading. Only the first call does anything. */
  void start() {
    boolean first =
        locked(() -> {
          boolean wasStarted = started;
          started = true;
          return !wasStarted;
        });
    if (!first) {
      return;
    }
    try {
      // Before the thread starts: what is announced from here on is noticed, and what was
      // appended before is found by the first pass.
      subscribe(notifier.subscribeToJournal(key, this::onNotification));
    } catch (RuntimeException e) {
      fail(e);
      return;
    }
    Thread.ofVirtual()
        .name("substrate-journal-reader")
        .uncaughtExceptionHandler((_, e) -> fail(e))
        .start(this::readUntilTheEnd);
  }

  private void subscribe(NotifierSubscription created) {
    boolean abandoned =
        locked(() -> {
          subscription = created;
          return members.isEmpty();
        });
    if (abandoned) {
      cancelSubscription();
    }
  }

  private void onNotification(Notification notification) {
    if (notification instanceof Notification.Deleted) {
      onDeleted();
      return;
    }
    locked(() -> {
      noticed = true;
      work.signal();
      return null;
    });
  }

  private void onDeleted() {
    close();
    everybody().forEach(member -> member.end(Handoff::markDeleted));
    // Last, so that a reader waiting for this doesn't end anybody in its own way first.
    locked(() -> {
      deleted = true;
      work.signal();
      return null;
    });
  }

  private void readUntilTheEnd() {
    try {
      boolean open = true;
      while (open && awaitWork()) {
        long pass = locked(() -> ++passes);
        open = read(pass);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      fail(e);
    }
  }

  /** Waits until it is time to read, and returns false once there is nobody left to read for. */
  private boolean awaitWork() throws InterruptedException {
    lock.lockInterruptibly();
    try {
      while (!closed) {
        long now = System.nanoTime();
        if (run == null) {
          work.await();
        } else if (isReadDueLocked(now)) {
          publicationsBeforeNotice = noticed ? publications : -1;
          noticed = false;
          retryNow = false;
          return true;
        } else {
          long untilRead = nextReadAt - now;
          long pause = Math.min(untilRead, run.nanosUntilTrim(now).orElse(untilRead));
          if (work.awaitNanos(pause) <= 0) {
            run.trim(System.nanoTime());
          }
        }
      }
      return false;
    } finally {
      lock.unlock();
    }
  }

  private boolean isReadDueLocked(long now) {
    // A notice doesn't cut a pause between failed reads short: a busy journal would leave none.
    return retryNow || (noticed && !outage.isOngoing()) || nextReadAt - now <= 0;
  }

  /** Reads what is new, and returns whether to go on. */
  private boolean read(long pass) throws InterruptedException {
    try {
      if (readToTheEnd()) {
        return !complete(pass);
      }
      locked(() -> {
        outage.succeeded();
        if (publications == publicationsBeforeNotice) {
          // Something changed that isn't after the run's position. Members that read for
          // themselves are behind it, so they have to look.
          publishedLocked();
        }
        readAgainIn(timings.pollInterval());
        return null;
      });
      return true;
    } catch (JournalExpiredException _) {
      expire(pass);
      return false;
    } catch (RuntimeException e) {
      return retry(pass, e);
    }
  }

  /** Publishes what is new, and returns whether that is all there will ever be. */
  private boolean readToTheEnd() {
    // A backend may return only part of what there is. More than one entry means there may be more,
    // so read on at once; a single entry is the usual case, and is not worth a second read.
    while (readAndPublish() > 1 && !isClosed()) {
      // keep reading
    }
    if (!spi.isComplete(key)) {
      return false;
    }
    // Nothing can be appended any more, so the first empty read is the end of the journal.
    while (readAndPublish() > 0 && !isClosed()) {
      // keep reading
    }
    return true;
  }

  private int readAndPublish() {
    while (true) {
      String position = locked(run::position);
      List<RawJournalEntry> batch = JournalReads.after(spi, key, position);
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
    boolean ends =
        locked(() -> {
          if (!closed && !Objects.equals(run.position(), lastReadFrom)) {
            return false;
          }
          closed = true;
          return true;
        });
    if (!ends) {
      return false;
    }
    registry.remove(key, this);
    locked(() -> {
      completed = true;
      giveUpOnLateMembersLocked(pass);
      publishedLocked();
      return null;
    });
    return true;
  }

  private void expire(long pass) throws InterruptedException {
    close();
    locked(() -> {
      giveUpOnLateMembersLocked(pass);
      return null;
    });
    awaitDeletionNotice();
    // If the notice came, everybody has ended already, and this changes nothing.
    everybody().stream()
        .filter(member -> member.joinedAt < pass)
        .forEach(member -> member.end(Handoff::markExpired));
  }

  private void awaitDeletionNotice() throws InterruptedException {
    long left = timings.deletionWait().toNanos();
    lock.lockInterruptibly();
    try {
      while (!deleted && !members.isEmpty() && left > 0) {
        left = work.awaitNanos(left);
      }
    } finally {
      lock.unlock();
    }
  }

  /** Ends whoever has waited too long for a read to succeed, and returns whether to go on. */
  private boolean retry(long pass, RuntimeException cause) {
    List<Member> outOfPatience = new ArrayList<>();
    boolean first = locked(() -> !outage.isOngoing());
    boolean nobodyLeft =
        locked(() -> {
          long now = System.nanoTime();
          readAgainIn(outage.failed(now));
          members.stream()
              .filter(member -> member.joinedAt < pass)
              .filter(member -> outage.isTooLongFor(member.registeredAtNanos, now))
              .forEach(outOfPatience::add);
          outOfPatience.forEach(members::remove);
          if (members.isEmpty()) {
            closed = true;
          }
          return members.isEmpty();
        });
    if (first) {
      log.warn("Reading journal '" + key + "' failed; trying again", cause);
    }
    if (nobodyLeft) {
      release();
    }
    outOfPatience.forEach(member -> member.end(handoff -> handoff.error(cause)));
    return !nobodyLeft;
  }

  /** Ends everybody after something that no retry can mend. */
  private void fail(Throwable cause) {
    log.error("The reader of journal '" + key + "' failed", cause);
    close();
    everybody().forEach(member -> member.end(handoff -> handoff.error(cause)));
  }

  /** Gives up the key. The members stay until they leave, and with them the notifier's notices. */
  private void close() {
    locked(() -> {
      closed = true;
      work.signal();
      return null;
    });
    registry.remove(key, this);
  }

  /** Lets go of everything outside this reader, once its last member is gone. */
  private void release() {
    registry.remove(key, this);
    cancelSubscription();
  }

  private void cancelSubscription() {
    NotifierSubscription open =
        locked(() -> {
          NotifierSubscription current = subscription;
          subscription = null;
          return current;
        });
    if (open != null) {
      open.cancel();
    }
  }

  private List<Member> everybody() {
    return locked(() -> List.copyOf(members));
  }

  private boolean isClosed() {
    return locked(() -> closed);
  }

  private void readAgainIn(Duration wait) {
    nextReadAt = System.nanoTime() + wait.toNanos();
  }

  private void giveUpOnLateMembersLocked(long pass) {
    members.stream()
        .filter(member -> member.joinedAt >= pass)
        .forEach(member -> {
          member.givenUp = true;
          member.news.signalAll();
        });
  }

  private void publishedLocked() {
    publications++;
    members.forEach(member -> member.news.signalAll());
  }
}
