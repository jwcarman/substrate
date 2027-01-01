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
package org.jwcarman.substrate.nats.journal;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.jwcarman.substrate.core.journal.JournalRef;

/**
 * Where this node's latest message went in the journals it used last, so that the next append can
 * do without a read. Being wrong costs a request and no more, because NATS refuses a message that
 * doesn't follow the last one.
 *
 * <p>The node's threads also take turns here. They would only refuse each other at NATS otherwise.
 */
final class JournalPositions {

  /** After that long, a thread goes on without its turn, so that a slow NATS doesn't add up. */
  private static final Duration LONGEST_WAIT = Duration.ofSeconds(1);

  private final LongSupplier nanos;
  private final Map<JournalRef, Place> places;

  /**
   * Creates it.
   *
   * @param capacity how many journals to remember
   * @param nanos what {@link System#nanoTime} returns
   */
  JournalPositions(int capacity, LongSupplier nanos) {
    this.nanos = nanos;
    this.places =
        new LinkedHashMap<>(16, 0.75f, true) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<JournalRef, Place> eldest) {
            return size() > capacity;
          }
        };
  }

  /** Runs something when it is this thread's turn with the journal. */
  <T> T inTurn(JournalRef journal, Supplier<T> work) {
    ReentrantLock turn = placeOf(journal).turn;
    boolean mine;
    try {
      mine = turn.tryLock(LONGEST_WAIT.toNanos(), TimeUnit.NANOSECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(
          "Interrupted while waiting to append to journal " + journal.key(), e);
    }
    try {
      return work.get();
    } finally {
      if (mine) {
        turn.unlock();
      }
    }
  }

  /** The time to pass to {@link #remember}, from before the message is sent. */
  long now() {
    return nanos.getAsLong();
  }

  /** Remembers a message of a journal that isn't completed. */
  void remember(
      JournalRef journal, long sequence, Duration inactivity, long sent, Instant deadline) {
    placeOf(journal).position.set(new Position(sequence, inactivity, sent, deadline));
  }

  void forget(JournalRef journal) {
    placeOf(journal).position.set(null);
  }

  /**
   * The latest message, unless so much time has passed that the journal may have expired. NATS
   * can't tell that: it keeps messages for up to a second longer, and entries for their own TTL.
   */
  Optional<Position> of(JournalRef journal) {
    return Optional.ofNullable(placeOf(journal).position.get())
        .filter(position ->
            position.inactivity().isZero()
                || nanos.getAsLong() - position.sent() < position.inactivity().toNanos() / 2);
  }

  private Place placeOf(JournalRef journal) {
    synchronized (places) {
      return places.computeIfAbsent(journal, _ -> new Place());
    }
  }

  /**
   * A message.
   *
   * @param sequence its sequence
   * @param inactivity the journal's inactivity TTL, or zero if it has none
   * @param sent when it was sent
   * @param deadline when the journal ends if nothing follows it
   */
  record Position(long sequence, Duration inactivity, long sent, Instant deadline) {}

  private static final class Place {
    private final ReentrantLock turn = new ReentrantLock(true); // Whoever waits longest is next.
    private final AtomicReference<Position> position = new AtomicReference<>();
  }
}
