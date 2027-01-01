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
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The time by the clock of NATS, which also stamps the messages. The clock of the node is only used
 * to tell how long ago NATS was asked.
 */
final class ServerClock {

  private static final Duration ASK_AGAIN_AFTER = Duration.ofMinutes(1);

  /** The time can be off by half of what the answer took, so a slow one is worth another try. */
  private static final Duration SLOW = Duration.ofMillis(100);

  private static final int TRIES = 3;

  private final Supplier<Instant> server;
  private final LongSupplier nanos;
  private final AtomicReference<Answer> answer = new AtomicReference<>();

  /**
   * Creates the clock.
   *
   * @param server asks NATS for its time
   * @param nanos what {@link System#nanoTime} returns
   */
  ServerClock(Supplier<Instant> server, LongSupplier nanos) {
    this.server = server;
    this.nanos = nanos;
  }

  Instant now() {
    Answer latest = answer.get();
    if (latest == null || nanos.getAsLong() - latest.nanos() > ASK_AGAIN_AFTER.toNanos()) {
      latest = ask();
      for (int tried = 1; tried < TRIES && latest.took() > SLOW.toNanos(); tried++) {
        Answer another = ask();
        latest = another.took() < latest.took() ? another : latest;
      }
      answer.set(latest);
    }
    return latest.time().plusNanos(nanos.getAsLong() - latest.nanos());
  }

  private Answer ask() {
    long asked = nanos.getAsLong();
    Instant time = server.get();
    long took = nanos.getAsLong() - asked;
    return new Answer(time, asked + took / 2, took);
  }

  /** What NATS said its time was at about {@code nanos}, and how long it took to say so. */
  private record Answer(Instant time, long nanos, long took) {}
}
