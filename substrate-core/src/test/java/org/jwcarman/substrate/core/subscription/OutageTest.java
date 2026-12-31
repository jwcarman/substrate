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
package org.jwcarman.substrate.core.subscription;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;

@DisplayNameGeneration(ReplaceUnderscores.class)
class OutageTest {

  /** Close to where System.nanoTime() wraps around, which it may do at any time. */
  private static final long START = Long.MAX_VALUE - Duration.ofSeconds(10).toNanos();

  private final Outage outage = new Outage(Duration.ofSeconds(30));

  @Test
  void retries_are_further_and_further_apart_up_to_five_seconds() {
    assertThat(Stream.generate(() -> outage.failed(START)).limit(6).map(Duration::toSeconds))
        .containsExactly(1L, 2L, 4L, 5L, 5L, 5L);
  }

  @Test
  void a_success_starts_the_next_outage_afresh() {
    outage.failed(START);
    outage.failed(at(20));
    outage.succeeded();

    assertThat(outage.isTooLongFor(START, at(40))).isFalse();
    assertThat(outage.failed(at(40))).isEqualTo(Duration.ofSeconds(1));
    assertThat(outage.isTooLongFor(START, at(69))).isFalse();
    assertThat(outage.isTooLongFor(START, at(70))).isTrue();
  }

  @Test
  void it_is_too_long_thirty_seconds_after_the_first_failure() {
    outage.failed(START);
    outage.failed(at(29));

    assertThat(outage.isTooLongFor(at(-100), at(29))).isFalse();
    assertThat(outage.isTooLongFor(at(-100), at(30))).isTrue();
  }

  @Test
  void a_subscriber_that_came_later_gets_the_full_time() {
    outage.failed(START);

    assertThat(outage.isTooLongFor(at(20), at(49))).isFalse();
    assertThat(outage.isTooLongFor(at(20), at(50))).isTrue();
  }

  @Test
  void without_patience_the_first_failure_is_too_much() {
    var impatient = new Outage(Duration.ZERO);
    assertThat(impatient.isTooLongFor(START, START)).isFalse();

    impatient.failed(START);

    assertThat(impatient.isTooLongFor(START, START)).isTrue();
  }

  private static long at(int seconds) {
    return START + Duration.ofSeconds(seconds).toNanos();
  }
}
