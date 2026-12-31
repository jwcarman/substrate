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

import java.util.Comparator;
import java.util.regex.Pattern;

/**
 * The orders of entry IDs that several backends share, for {@link JournalSpi#idOrder()}. Each
 * refuses an ID in another format with an {@link IllegalArgumentException}.
 */
public final class JournalIdOrder {

  private static final Pattern NUMBER = Pattern.compile("\\d+");
  private static final Pattern NUMBER_AND_SEQUENCE = Pattern.compile("\\d+(-\\d+)?");
  private static final Pattern CANONICAL_UUID =
      Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");

  private JournalIdOrder() {}

  /**
   * Orders IDs that are one number, such as {@code 42}.
   *
   * @return the order
   */
  public static Comparator<String> byNumber() {
    return Comparator.comparingLong(id -> Long.parseLong(require(NUMBER, id)));
  }

  /**
   * Orders IDs that are a number and a sequence, such as {@code 1735600000000-3}. A missing
   * sequence counts as 0.
   *
   * @return the order
   */
  public static Comparator<String> byNumberAndSequence() {
    return (a, b) -> {
      String[] left = require(NUMBER_AND_SEQUENCE, a).split("-");
      String[] right = require(NUMBER_AND_SEQUENCE, b).split("-");
      int byNumber =
          Long.compareUnsigned(Long.parseUnsignedLong(left[0]), Long.parseUnsignedLong(right[0]));
      return byNumber != 0 ? byNumber : Long.compareUnsigned(sequence(left), sequence(right));
    };
  }

  /**
   * Orders UUIDs by their text, for backends that store and compare them as text. Only the
   * canonical lower-case form is accepted, because the store would order any other differently.
   *
   * @return the order
   */
  public static Comparator<String> byUuidText() {
    return (a, b) -> require(CANONICAL_UUID, a).compareTo(require(CANONICAL_UUID, b));
  }

  private static long sequence(String[] parts) {
    return parts.length == 2 ? Long.parseUnsignedLong(parts[1]) : 0;
  }

  private static String require(Pattern format, String id) {
    if (!format.matcher(id).matches()) {
      throw new IllegalArgumentException("Not an entry ID of this journal backend: '" + id + "'");
    }
    return id;
  }
}
