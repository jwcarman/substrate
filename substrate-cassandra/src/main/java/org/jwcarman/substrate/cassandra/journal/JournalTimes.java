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
import java.time.Instant;

/** Ends of journals and entries, in milliseconds. Zero stands for no end. */
final class JournalTimes {

  /** The longest TTL that is kept. Longer ones are as good as this. */
  private static final Duration LONGEST = Duration.ofDays(365_000);

  /** Cassandra refuses a longer TTL. */
  private static final long LONGEST_IN_CASSANDRA = Duration.ofDays(20L * 365).toSeconds();

  /** Before version 5, Cassandra refuses a TTL that ends after 2038-01-19. This is a day less. */
  private static final long LAST_IN_CASSANDRA =
      Instant.parse("2038-01-18T00:00:00Z").getEpochSecond();

  private JournalTimes() {}

  /** Returns a TTL in milliseconds. */
  static long millis(Duration ttl) {
    return ttl.compareTo(LONGEST) > 0 ? LONGEST.toMillis() : ttl.toMillis();
  }

  /** Returns when a TTL that starts now has run out. */
  static long end(long now, long ttl) {
    return ttl == 0 ? 0 : now + ttl;
  }

  static boolean hasPassed(long end) {
    return end != 0 && end <= System.currentTimeMillis();
  }

  /**
   * Returns the TTL in seconds after which Cassandra may remove a row, or zero if the row has no
   * end or one that Cassandra doesn't accept.
   *
   * @param end when the row is no longer needed
   * @param more how much longer it is kept, because clocks differ
   */
  static int inCassandra(long end, Duration more) {
    if (end == 0) {
      return 0;
    }
    long now = System.currentTimeMillis();
    long last = Math.ceilDiv(end + more.toMillis(), 1000);
    long seconds = Math.max(1, last - now / 1000);
    return seconds > LONGEST_IN_CASSANDRA || last > LAST_IN_CASSANDRA ? 0 : (int) seconds;
  }
}
