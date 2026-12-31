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
import org.jwcarman.substrate.nats.journal.JournalMessage.Kind;

/**
 * A message as NATS has it.
 *
 * @param sequence its place in the stream
 * @param previous the sequence of the journal's message before it, or 0 if there was none
 * @param time when NATS stored it
 * @param message what it says
 */
record StoredMessage(long sequence, long previous, Instant time, JournalMessage message) {

  Kind kind() {
    return message.kind();
  }

  /** The sequence at which its journal begins, which no other journal has. */
  long start() {
    return kind() == Kind.CREATED ? sequence : message.start();
  }

  /** Whether the journal whose last message this is lives. */
  boolean isLive(Instant now) {
    return kind() != Kind.DELETED && isInTime() && now.isBefore(deadline());
  }

  /** Whether the journal still lived when NATS stored this. If not, this doesn't revive it. */
  boolean isInTime() {
    return time.isBefore(message.deadline());
  }

  /** When the journal ends if nothing follows this message. */
  Instant deadline() {
    Duration ttl = kind() == Kind.COMPLETED ? message.ttl() : message.inactivity();
    return ttl.isZero() ? JournalMessage.NEVER : time.plus(ttl);
  }

  /** Whether this is an entry whose TTL hasn't run out. */
  boolean isReadable(Instant now) {
    return kind() == Kind.ENTRY
        && (message.ttl().isZero() || now.isBefore(time.plus(message.ttl())));
  }

  JournalMessage thenEntry(byte[] data, Duration ttl) {
    return JournalMessage.entry(start(), message.inactivity(), ttl, deadline(), data);
  }

  JournalMessage thenCompleted(Duration retention, Instant now) {
    return JournalMessage.completed(
        start(), message.inactivity(), retention, keptFor(now), deadline());
  }

  JournalMessage thenDeleted(Instant now) {
    return JournalMessage.deleted(start(), message.inactivity(), keptFor(now));
  }

  /**
   * How much longer this has to be outlived. Only a completed journal can live for longer than its
   * inactivity TTL.
   */
  private Duration keptFor(Instant now) {
    if (kind() != Kind.COMPLETED) {
      return Duration.ofMillis(1);
    }
    if (message.serverTtl().isZero()) {
      return Duration.ZERO;
    }
    Duration left = Duration.between(now, time.plus(message.serverTtl()));
    return left.isPositive() ? left : Duration.ofMillis(1);
  }
}
