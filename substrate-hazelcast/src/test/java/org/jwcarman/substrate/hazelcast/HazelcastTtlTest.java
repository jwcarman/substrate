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

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;

@DisplayNameGeneration(ReplaceUnderscores.class)
class HazelcastTtlTest {

  @Test
  void is_a_second_more_than_the_ttl_rounded_up() {
    assertThat(HazelcastTtl.toMillis(Duration.ofNanos(1))).isEqualTo(2_000);
    assertThat(HazelcastTtl.toMillis(Duration.ofMillis(300))).isEqualTo(2_000);
    assertThat(HazelcastTtl.toMillis(Duration.ofSeconds(1))).isEqualTo(2_000);
    assertThat(HazelcastTtl.toMillis(Duration.ofMillis(1_001))).isEqualTo(3_000);
  }

  @Test
  void of_any_length_does_not_overflow() {
    assertThat(HazelcastTtl.toMillis(Duration.ofSeconds(Long.MAX_VALUE, 1)))
        .isEqualTo(Integer.MAX_VALUE * 1_000L);
  }
}
