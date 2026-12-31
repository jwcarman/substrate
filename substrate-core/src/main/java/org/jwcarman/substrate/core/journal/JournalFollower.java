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
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jwcarman.substrate.core.journal.JournalReader.Look;
import org.jwcarman.substrate.core.journal.JournalReader.Member;
import org.jwcarman.substrate.core.subscription.BoundedQueueHandoff;
import org.jwcarman.substrate.core.subscription.Outage;
import org.jwcarman.substrate.journal.JournalEntry;
import org.jwcarman.substrate.journal.JournalExpiredException;

/**
 * Brings one subscription the entries of its journal, on a thread of its own: from the shared
 * reader, or from the backend as long as the subscription is behind what the reader keeps. A slow
 * subscriber therefore holds up nobody but itself.
 */
final class JournalFollower<T> {

  private static final Log log = LogFactory.getLog(JournalFollower.class);

  private static final Duration UNTIL_THERE_IS_NEWS = Duration.ofSeconds(Long.MAX_VALUE);

  private final JournalRef journal;
  private final JournalSpi spi;
  private final JournalReaders readers;
  private final BoundedQueueHandoff<JournalEntry<T>> handoff;
  private final Function<RawJournalEntry, JournalEntry<T>> decode;
  private final List<RawJournalEntry> preload;
  private final long startedAtNanos = System.nanoTime();
  private final Outage outage;

  /** Written by this follower's thread only; read by whoever cancels the subscription. */
  private final AtomicReference<Member> member = new AtomicReference<>();

  private String position;

  private JournalFollower(
      JournalRef journal,
      JournalSpi spi,
      JournalReaders readers,
      BoundedQueueHandoff<JournalEntry<T>> handoff,
      Function<RawJournalEntry, JournalEntry<T>> decode,
      String position,
      List<RawJournalEntry> preload) {
    this.journal = journal;
    this.spi = spi;
    this.readers = readers;
    this.handoff = handoff;
    this.decode = decode;
    this.position = position;
    this.preload = preload;
    this.outage = new Outage(readers.timings().errorAfter());
    // Before the thread starts, so that a deletion right after subscribing is noticed.
    this.member.set(readers.join(journal, handoff));
  }

  /**
   * Starts bringing entries to the handoff.
   *
   * @param position the ID of the entry to start after, or {@code null} for the beginning
   * @param preload entries to deliver first, which lead up to that position
   * @return ends the follower; to be called once the handoff has its end
   */
  static <T> Runnable start(
      JournalRef journal,
      JournalSpi spi,
      JournalReaders readers,
      BoundedQueueHandoff<JournalEntry<T>> handoff,
      Function<RawJournalEntry, JournalEntry<T>> decode,
      String position,
      List<RawJournalEntry> preload) {
    var follower = new JournalFollower<>(journal, spi, readers, handoff, decode, position, preload);
    Thread.ofVirtual()
        .name("substrate-journal-follower")
        .uncaughtExceptionHandler((_, e) -> follower.fail(e))
        .start(follower::run);
    return () -> follower.member.get().wake();
  }

  private void run() {
    try {
      deliver(preload);
      follow();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      fail(e);
    } catch (RuntimeException e) {
      fail(e);
    } finally {
      member.get().leave();
    }
  }

  private void follow() throws InterruptedException {
    try {
      while (!handoff.isTerminated()) {
        // Taken before looking, so that what is published in between ends the wait.
        long seen = member.get().publications();
        switch (member.get().look(position)) {
          case Look.Entries(List<RawJournalEntry> entries) -> {
            outage.succeeded();
            deliver(entries);
          }
          case Look.CaughtUp _ -> {
            outage.succeeded();
            member.get().await(seen, UNTIL_THERE_IS_NEWS);
          }
          case Look.Completed(boolean caughtUp) -> finish(caughtUp);
          case Look.Elsewhere _ -> readOn(seen);
          case Look.GivenUp _ -> joinAgain();
        }
      }
    } catch (JournalExpiredException _) {
      // A delete removes the data before it sends its notice, so this may be a deletion.
      member.get().awaitEnd(readers.timings().deletionWait());
      handoff.markExpired();
    }
  }

  /** Reads what the shared reader doesn't have, and offers it this position if that is nothing. */
  private void readOn(long seen) throws InterruptedException {
    Optional<List<RawJournalEntry>> read = readBackend();
    if (read.isEmpty()) {
      return;
    }
    if (!read.get().isEmpty()) {
      deliver(read.get());
    } else if (!member.get().seed(position)) {
      // If the reader started since this looked, that counts as news, and this looks again at once.
      member.get().await(seen, readers.timings().pollInterval());
    }
  }

  private void finish(boolean caughtUp) throws InterruptedException {
    if (caughtUp) {
      handoff.markCompleted();
      return;
    }
    Optional<List<RawJournalEntry>> read = readBackend();
    if (read.isPresent() && read.get().isEmpty()) {
      handoff.markCompleted();
    } else {
      deliver(read.orElse(List.of()));
    }
  }

  private void joinAgain() {
    Member previous = member.get();
    // The new one first, so that no notice of a deletion falls in between.
    member.set(readers.join(journal, handoff));
    previous.leave();
  }

  /**
   * Reads from this subscription's position.
   *
   * @return what came next, or empty if the read failed, in which case this has waited a while
   */
  private Optional<List<RawJournalEntry>> readBackend() throws InterruptedException {
    try {
      List<RawJournalEntry> entries = JournalReads.after(spi, journal, position);
      outage.succeeded();
      return Optional.of(entries);
    } catch (JournalExpiredException e) {
      throw e;
    } catch (RuntimeException e) {
      if (!outage.isOngoing()) {
        log.warn("Reading journal '" + journal.key() + "' failed; trying again", e);
      }
      long now = System.nanoTime();
      Duration wait = outage.failed(now);
      if (outage.isTooLongFor(startedAtNanos, now)) {
        throw e;
      }
      member.get().awaitEnd(wait);
      return Optional.empty();
    }
  }

  private void deliver(List<RawJournalEntry> entries) {
    for (RawJournalEntry entry : entries) {
      if (handoff.isTerminated()) {
        return;
      }
      JournalEntry<T> decoded;
      try {
        decoded = decode.apply(entry);
      } catch (RuntimeException e) {
        failToDecode(entry, e);
        return;
      }
      handoff.deliver(decoded);
      position = entry.id();
    }
  }

  private void failToDecode(RawJournalEntry entry, RuntimeException cause) {
    // Without the exception: codecs quote what they can't read. The subscriber gets all of it.
    log.warn(
        "Entry "
            + entry.id()
            + " of journal '"
            + journal.key()
            + "' could not be decoded ("
            + cause.getClass().getName()
            + "); the subscription ends");
    handoff.error(cause);
  }

  private void fail(Throwable cause) {
    log.warn("A subscription to journal '" + journal.key() + "' failed", cause);
    handoff.error(cause);
  }
}
