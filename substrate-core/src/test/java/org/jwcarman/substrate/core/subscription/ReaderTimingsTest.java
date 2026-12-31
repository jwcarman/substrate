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
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;

@DisplayNameGeneration(ReplaceUnderscores.class)
class ReaderTimingsTest {

  private static final Duration SECOND = Duration.ofSeconds(1);

  @Test
  void keeps_ordinary_times() {
    var timings = ReaderTimings.of(SECOND, Duration.ZERO);

    assertThat(timings.pollInterval()).isEqualTo(SECOND);
    assertThat(timings.errorAfter()).isZero();
  }

  @Test
  void rejects_an_interval_of_zero() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> ReaderTimings.of(Duration.ZERO, SECOND))
        .withMessage("pollInterval must be positive: PT0S");
  }

  @Test
  void rejects_a_negative_error_after() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> ReaderTimings.of(SECOND, SECOND.negated()))
        .withMessage("errorAfter must not be negative: PT-1S");
  }

  @Test
  void shortens_times_too_long_to_count_in_nanoseconds() {
    var forever = ChronoUnit.FOREVER.getDuration();

    var timings = new ReaderTimings(forever, forever, forever, forever);

    assertThat(timings.pollInterval().toNanos()).isPositive();
    assertThat(timings.errorAfter()).isEqualTo(timings.pollInterval());
    assertThat(timings.keepFor()).isEqualTo(timings.pollInterval());
    assertThat(timings.deletionWait()).isEqualTo(timings.pollInterval());
  }
}
