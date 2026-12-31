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

import java.util.Comparator;
import java.util.UUID;

/**
 * The order in which Cassandra sorts a {@code TIMEUUID} column: by time, and then by the other
 * eight bytes, each compared as a signed byte. Neither the text nor {@link UUID#compareTo} gives
 * that order.
 */
enum TimeUuidOrder implements Comparator<String> {
  INSTANCE;

  @Override
  public int compare(String a, String b) {
    UUID left = parse(a);
    UUID right = parse(b);
    int byTime = Long.compare(left.timestamp(), right.timestamp());
    if (byTime != 0) {
      return byTime;
    }
    for (int shift = Long.SIZE - Byte.SIZE; shift >= 0; shift -= Byte.SIZE) {
      int byByte =
          Byte.compare(
              (byte) (left.getLeastSignificantBits() >> shift),
              (byte) (right.getLeastSignificantBits() >> shift));
      if (byByte != 0) {
        return byByte;
      }
    }
    return 0;
  }

  private static UUID parse(String id) {
    UUID uuid = UUID.fromString(id);
    if (uuid.version() != 1) {
      throw new IllegalArgumentException("Not an entry ID of this journal backend: '" + id + "'");
    }
    return uuid;
  }
}
