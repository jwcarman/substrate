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

import io.nats.client.impl.Headers;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;

/**
 * What a message of a journal says, apart from its place in the stream. The last message of a
 * journal is also its record.
 *
 * @param kind what the message is about
 * @param start the sequence of the journal's {@code CREATED} message, or 0 on that message itself
 * @param inactivity the journal's inactivity TTL, or zero if it has none
 * @param ttl the TTL of the entry, or of a completed journal, or zero if it has none
 * @param serverTtl after how long NATS removes the message, or zero if it never does. That must not
 *     be before the journal's earlier messages have lost their effect: the last of them becomes the
 *     journal's last message then.
 * @param deadline when the journal ends unless this is stored before. NATS doesn't look at the
 *     time, so it also takes a message that the network has held up for too long.
 * @param data the entry
 */
record JournalMessage(
    Kind kind,
    long start,
    Duration inactivity,
    Duration ttl,
    Duration serverTtl,
    Instant deadline,
    byte[] data) {

  enum Kind {
    CREATED,
    ENTRY,
    COMPLETED,
    DELETED
  }

  private static final String KIND = "Substrate-Kind";
  private static final String START = "Substrate-Start";
  private static final String INACTIVITY = "Substrate-Inactivity";
  private static final String TTL = "Substrate-Ttl";
  private static final String SERVER_TTL = "Substrate-Server-Ttl";

  private static final String DEADLINE = "Substrate-Deadline";

  /** The deadline of a journal that never ends. */
  static final Instant NEVER = Instant.ofEpochMilli(Long.MAX_VALUE);

  private static final byte[] NOTHING = {};

  /** Longer TTLs are as good as this one, and would only overflow. */
  private static final Duration LONGEST = Duration.ofDays(36_500);

  static JournalMessage created(Duration inactivity) {
    Duration kept = kept(inactivity);
    return new JournalMessage(Kind.CREATED, 0, kept, Duration.ZERO, kept, NEVER, NOTHING);
  }

  static JournalMessage entry(
      long start, Duration inactivity, Duration ttl, Instant deadline, byte[] data) {
    Duration kept = kept(ttl);
    return new JournalMessage(
        Kind.ENTRY, start, inactivity, kept, longest(kept, inactivity), deadline, data);
  }

  /**
   * The end of a journal's appends.
   *
   * @param earlier how much longer NATS keeps an earlier end of them, or zero if for ever
   */
  static JournalMessage completed(
      long start, Duration inactivity, Duration retention, Duration earlier, Instant deadline) {
    Duration kept = kept(retention);
    return new JournalMessage(
        Kind.COMPLETED,
        start,
        inactivity,
        kept,
        longest(kept, longest(inactivity, earlier)),
        deadline,
        NOTHING);
  }

  static JournalMessage deleted(long start, Duration inactivity, Duration earlier) {
    return new JournalMessage(
        Kind.DELETED,
        start,
        inactivity,
        Duration.ZERO,
        longest(inactivity, earlier),
        NEVER,
        NOTHING);
  }

  static JournalMessage from(Headers headers, byte[] data) {
    return new JournalMessage(
        Kind.valueOf(headers.getFirst(KIND).toUpperCase(Locale.ROOT)),
        Long.parseLong(headers.getFirst(START)),
        millis(headers, INACTIVITY),
        millis(headers, TTL),
        millis(headers, SERVER_TTL),
        Instant.ofEpochMilli(Long.parseLong(headers.getFirst(DEADLINE))),
        data == null ? NOTHING : data);
  }

  Headers headers() {
    return new Headers()
        .add(KIND, kind.name().toLowerCase(Locale.ROOT))
        .add(START, Long.toString(start))
        .add(INACTIVITY, Long.toString(inactivity.toMillis()))
        .add(TTL, Long.toString(ttl.toMillis()))
        .add(SERVER_TTL, Long.toString(serverTtl.toMillis()))
        .add(DEADLINE, Long.toString(deadline.toEpochMilli()));
  }

  private static Duration millis(Headers headers, String name) {
    return Duration.ofMillis(Long.parseLong(headers.getFirst(name)));
  }

  /** The headers hold milliseconds. A TTL under one is still a TTL. */
  private static Duration kept(Duration ttl) {
    if (ttl.isZero()) {
      return ttl;
    }
    Duration atMost = ttl.compareTo(LONGEST) > 0 ? LONGEST : ttl;
    return Duration.ofMillis(Math.max(1, atMost.toMillis()));
  }

  private static Duration longest(Duration one, Duration other) {
    if (one.isZero() || other.isZero()) {
      return Duration.ZERO;
    }
    return one.compareTo(other) > 0 ? one : other;
  }
}
