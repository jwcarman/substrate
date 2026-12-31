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

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;

@DisplayNameGeneration(ReplaceUnderscores.class)
class ServerClockTest {

  private static final Instant SERVER = Instant.parse("2020-01-01T00:00:00Z");

  private final AtomicLong nanos = new AtomicLong(-5);
  private final AtomicInteger asked = new AtomicInteger();
  private final ServerClock clock =
      new ServerClock(
          () -> {
            asked.incrementAndGet();
            nanos.addAndGet(100); // The answer takes a while.
            return SERVER;
          },
          nanos::get);

  @Test
  void goes_by_the_time_of_nats_halfway_through_the_request() {
    assertThat(clock.now()).isEqualTo(SERVER.plusNanos(50));
  }

  @Test
  void goes_on_without_asking() {
    clock.now();

    nanos.addAndGet(Duration.ofSeconds(59).toNanos());

    assertThat(clock.now()).isEqualTo(SERVER.plusSeconds(59).plusNanos(50));
    assertThat(asked).hasValue(1);
  }

  @Test
  void asks_again_after_a_minute() {
    clock.now();

    nanos.addAndGet(Duration.ofSeconds(61).toNanos());

    assertThat(clock.now()).isEqualTo(SERVER.plusNanos(50));
    assertThat(asked).hasValue(2);
  }

  @Test
  void prefers_a_quick_answer_to_a_slow_one() {
    Iterator<Duration> trips =
        List.of(Duration.ofSeconds(2), Duration.ofMillis(10), Duration.ofSeconds(9)).iterator();
    ServerClock patient =
        new ServerClock(
            () -> {
              nanos.addAndGet(trips.next().toNanos());
              return SERVER;
            },
            nanos::get);

    assertThat(patient.now()).isEqualTo(SERVER.plusMillis(5));
  }

  @Test
  void takes_the_best_of_three_slow_answers() {
    Iterator<Duration> trips =
        List.of(Duration.ofSeconds(4), Duration.ofSeconds(2), Duration.ofSeconds(8)).iterator();
    ServerClock patient =
        new ServerClock(
            () -> {
              nanos.addAndGet(trips.next().toNanos());
              return SERVER;
            },
            nanos::get);

    assertThat(patient.now()).isEqualTo(SERVER.plusSeconds(1).plusSeconds(8));
  }
}
