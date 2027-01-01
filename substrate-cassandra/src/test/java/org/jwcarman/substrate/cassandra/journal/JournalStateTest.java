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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.time.Duration;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

@DisplayNameGeneration(ReplaceUnderscores.class)
class JournalStateTest {

  /** A journal that began an hour ago. */
  private static JournalState old() {
    long start = (System.currentTimeMillis() - 3_600_000) * JournalState.IDS_PER_MILLI;
    JournalState created = JournalState.NONE.thenCreated(Duration.ofDays(1));
    return new JournalState(
        created.kind(),
        created.mark(),
        start,
        start,
        created.deadline(),
        created.inactivity(),
        0,
        0,
        false);
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Where_a_reader_begins {

    @Test
    void is_a_minute_before_the_oldest_entry_that_can_be_alive() {
      JournalState state =
          old().thenEntry(1, Duration.ofMinutes(5)).thenEntry(1, Duration.ofSeconds(1));

      assertThat(state.before() / JournalState.IDS_PER_MILLI)
          .isCloseTo(System.currentTimeMillis() - 360_000, within(5_000L));
    }

    @Test
    void is_the_start_once_an_entry_had_no_ttl() {
      JournalState state = old().thenEntry(1, Duration.ZERO).thenEntry(1, Duration.ofSeconds(1));

      assertThat(state.before()).isEqualTo(state.start());
    }

    @Test
    void is_never_before_the_start() {
      JournalState state = old().thenEntry(1, Duration.ofHours(2));

      assertThat(state.before()).isEqualTo(state.start());
    }
  }
}
