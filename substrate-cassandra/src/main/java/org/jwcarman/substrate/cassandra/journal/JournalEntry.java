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

import java.nio.ByteBuffer;
import java.time.Duration;

/**
 * An entry as it is stored.
 *
 * @param id its ID
 * @param time when it was appended, in milliseconds
 * @param expires when its TTL runs out, or zero if it has none
 * @param data what the application appended
 */
record JournalEntry(long id, long time, long expires, ByteBuffer data) {

  /** How long an entry is kept after its end, because clocks differ. */
  static final Duration KEPT = Duration.ofMinutes(1);

  static JournalEntry of(long id, byte[] data, Duration ttl) {
    long now = System.currentTimeMillis();
    return new JournalEntry(
        id, now, JournalTimes.end(now, JournalTimes.millis(ttl)), ByteBuffer.wrap(data));
  }

  /** The TTL in seconds of an entry that ends then. */
  static int ttl(long expires) {
    return JournalTimes.inCassandra(expires, KEPT);
  }

  int size() {
    return data.remaining();
  }

  byte[] bytes() {
    byte[] bytes = new byte[data.remaining()];
    data.duplicate().get(bytes);
    return bytes;
  }
}
