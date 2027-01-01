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
package org.jwcarman.substrate.cassandra.journal;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * What is known of a journal. Every change of the journal replaces it, with a mark of its own.
 *
 * @param kind whether the journal takes entries, is completed, or has been deleted
 * @param mark tells this state from all others; {@code null} if nothing is stored
 * @param start less than the ID of the journal's first entry, and its token
 * @param last the ID of the newest entry, or {@code start} if there has been none
 * @param deadline when the journal expires, or zero for never
 * @param inactivity the TTL that starts again with each entry, in milliseconds
 * @param longest the longest TTL of an entry so far, or {@link #ENDLESS} if one had none
 * @param largest the size of the largest entry so far, in bytes
 * @param listed whether the journal is on the list of those that have to be cleaned up
 */
record JournalState(
    Kind kind,
    UUID mark,
    long start,
    long last,
    long deadline,
    long inactivity,
    long longest,
    int largest,
    boolean listed) {

  enum Kind {
    LIVE,
    COMPLETED,
    GONE
  }

  /** There is no journal. */
  static final JournalState NONE = new JournalState(Kind.GONE, null, 0, 0, 0, 0, 0, 0, false);

  static final long ENDLESS = -1;

  /** How many IDs there are for each millisecond. */
  static final long IDS_PER_MILLI = 1_000_000;

  /** How long a state is kept after the journal's end, because clocks differ. */
  private static final Duration KEPT = Duration.ofHours(1);

  boolean isLive() {
    return kind != Kind.GONE && !JournalTimes.hasPassed(deadline);
  }

  boolean isCompleted() {
    return kind == Kind.COMPLETED;
  }

  boolean isOf(long journal) {
    return start == journal && mark != null;
  }

  /** The TTL of this state's row in seconds. */
  int ttl() {
    return kind == Kind.GONE ? (int) KEPT.toSeconds() : JournalTimes.inCassandra(deadline, KEPT);
  }

  private boolean staysForGood() {
    return deadline != 0 && ttl() == 0;
  }

  /** The state of a new journal that gets the name after this one. */
  JournalState thenCreated(Duration inactivityTtl) {
    long now = System.currentTimeMillis();
    long ttl = JournalTimes.millis(inactivityTtl);
    long first =
        Math.max(
            last + 1, now * IDS_PER_MILLI + ThreadLocalRandom.current().nextLong(IDS_PER_MILLI));
    JournalState created =
        new JournalState(
            Kind.LIVE,
            UUID.randomUUID(),
            first,
            first,
            JournalTimes.end(now, ttl),
            ttl,
            0,
            0,
            false);
    return created.staysForGood() ? created.onTheList() : created;
  }

  private JournalState onTheList() {
    return new JournalState(kind, mark, start, last, deadline, inactivity, longest, largest, true);
  }

  /** The state after one more entry. */
  JournalState thenEntry(int size, Duration entryTtl) {
    long now = System.currentTimeMillis();
    long ttl = JournalTimes.millis(entryTtl);
    JournalState next =
        new JournalState(
            kind,
            UUID.randomUUID(),
            start,
            Math.max(last + 1, now * IDS_PER_MILLI),
            JournalTimes.end(now, inactivity),
            inactivity,
            ttl == 0 || longest == ENDLESS ? ENDLESS : Math.max(longest, ttl),
            Math.max(largest, size),
            listed);
    boolean entryStays = JournalEntry.ttl(JournalTimes.end(now, ttl)) == 0;
    return entryStays || next.staysForGood() ? next.onTheList() : next;
  }

  JournalState thenCompleted(Duration retentionTtl) {
    long end = JournalTimes.end(System.currentTimeMillis(), JournalTimes.millis(retentionTtl));
    JournalState next =
        new JournalState(
            Kind.COMPLETED,
            UUID.randomUUID(),
            start,
            last,
            end,
            inactivity,
            longest,
            largest,
            listed);
    return next.staysForGood() ? next.onTheList() : next;
  }

  JournalState thenGone() {
    return new JournalState(
        Kind.GONE, UUID.randomUUID(), start, last, deadline, inactivity, longest, largest, listed);
  }

  /** No entry with this ID or a lower one can still be read. */
  long before() {
    if (longest == ENDLESS) {
      return start;
    }
    long oldest = System.currentTimeMillis() - longest - JournalEntry.KEPT.toMillis();
    return Math.max(start, oldest <= 0 ? 0 : oldest * IDS_PER_MILLI - 1);
  }
}
