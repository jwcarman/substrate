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
package org.jwcarman.substrate.hazelcast;

import java.time.Duration;

/** The TTLs to give Hazelcast, so that nothing expires before its time. */
public final class HazelcastTtl {

  private HazelcastTtl() {}

  /**
   * Returns the TTL to give Hazelcast for one that the application asked for.
   *
   * <p>Hazelcast counts in whole seconds, and from the last full second on, so an entry can expire
   * up to a second early. That is why this is one second more than the TTL rounded up. The entry
   * then lives for less than two seconds longer than asked for.
   *
   * @param ttl how long the entry has to live, more than zero
   * @return the TTL for Hazelcast, in milliseconds
   */
  public static long toMillis(Duration ttl) {
    // Hazelcast takes Integer.MAX_VALUE seconds or more as no expiry at all.
    long seconds = Math.min(ttl.toSeconds(), Integer.MAX_VALUE - 2L);
    return Duration.ofSeconds(seconds + (ttl.getNano() > 0 ? 2 : 1)).toMillis();
  }
}
