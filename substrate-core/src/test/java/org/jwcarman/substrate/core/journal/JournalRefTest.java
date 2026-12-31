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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;

@DisplayNameGeneration(ReplaceUnderscores.class)
class JournalRefTest {

  @Test
  void journals_with_one_key_have_channels_of_their_own() {
    var first = new JournalRef("substrate:journal:orders", "a");
    var second = new JournalRef("substrate:journal:orders", "b");

    assertThat(first.channel()).isNotEqualTo(second.channel());
    assertThat(first.channel()).isEqualTo(new JournalRef(first.key(), "a").channel());
  }

  @Test
  void without_a_token_the_channel_is_the_key() {
    var journal = JournalRef.untold("substrate:journal:orders");

    assertThat(journal.token()).isEmpty();
    assertThat(journal.channel()).isEqualTo("substrate:journal:orders");
  }

  @Test
  void both_parts_are_required() {
    assertThatNullPointerException().isThrownBy(() -> new JournalRef(null, "a"));
    assertThatNullPointerException().isThrownBy(() -> new JournalRef("key", null));
  }
}
