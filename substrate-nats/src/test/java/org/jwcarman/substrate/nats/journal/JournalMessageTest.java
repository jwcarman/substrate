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
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.nats.journal.JournalMessage.Kind;

@DisplayNameGeneration(ReplaceUnderscores.class)
class JournalMessageTest {

  private static final Instant T0 = Instant.parse("2026-12-31T12:00:00Z");
  private static final Duration NONE = Duration.ZERO;
  private static final Duration INACTIVITY = Duration.ofSeconds(10);
  private static final Duration SHORTER = Duration.ofSeconds(3);
  private static final Duration LONGER = Duration.ofSeconds(60);
  private static final byte[] DATA = {1, 2};

  private static StoredMessage stored(JournalMessage message) {
    return new StoredMessage(7, 6, T0, message);
  }

  private static StoredMessage created(Duration inactivity) {
    return stored(JournalMessage.created(inactivity));
  }

  private static StoredMessage completed(Duration inactivity, Duration retention) {
    return stored(created(inactivity).thenCompleted(retention, T0));
  }

  private static void assertLivesFor(StoredMessage last, Duration time) {
    assertThat(last.isLive(T0.plus(time).minusNanos(1))).isTrue();
    assertThat(last.isLive(T0.plus(time))).isFalse();
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class The_journal_lives {

    @Test
    void for_its_inactivity_ttl_after_it_was_created() {
      assertLivesFor(created(INACTIVITY), INACTIVITY);
    }

    @Test
    void for_its_inactivity_ttl_after_an_entry_whatever_the_entrys_ttl() {
      assertLivesFor(stored(created(INACTIVITY).thenEntry(DATA, SHORTER)), INACTIVITY);
      assertLivesFor(stored(created(INACTIVITY).thenEntry(DATA, LONGER)), INACTIVITY);
      assertLivesFor(stored(created(INACTIVITY).thenEntry(DATA, NONE)), INACTIVITY);
    }

    @Test
    void for_its_retention_ttl_once_completed() {
      assertLivesFor(completed(INACTIVITY, SHORTER), SHORTER);
      assertLivesFor(completed(INACTIVITY, LONGER), LONGER);
      assertLivesFor(completed(NONE, SHORTER), SHORTER);
    }

    @Test
    void for_ever_without_the_ttl_that_counts() {
      Instant late = T0.plus(Duration.ofDays(365_000));

      assertThat(created(NONE).isLive(late)).isTrue();
      assertThat(stored(created(NONE).thenEntry(DATA, SHORTER)).isLive(late)).isTrue();
      assertThat(completed(INACTIVITY, NONE).isLive(late)).isTrue();
    }

    @Test
    void no_longer_if_the_message_was_stored_too_late() {
      JournalMessage entry = created(INACTIVITY).thenEntry(DATA, NONE);
      JournalMessage end = created(INACTIVITY).thenCompleted(NONE, T0);
      Instant late = T0.plus(INACTIVITY);
      Instant inTime = late.minusMillis(1);

      assertThat(new StoredMessage(8, 7, inTime, entry).isLive(inTime)).isTrue();
      assertThat(new StoredMessage(8, 7, late, entry).isLive(late)).isFalse();
      assertThat(new StoredMessage(8, 7, inTime, end).isLive(inTime)).isTrue();
      assertThat(new StoredMessage(8, 7, late, end).isLive(late)).isFalse();
    }

    @Test
    void no_longer_if_a_second_completion_came_after_the_retention_ttl() {
      JournalMessage again = completed(NONE, SHORTER).thenCompleted(LONGER, T0);

      assertThat(new StoredMessage(8, 7, T0.plus(SHORTER), again).isLive(T0.plus(SHORTER)))
          .isFalse();
    }

    @Test
    void no_longer_once_deleted() {
      assertThat(stored(created(NONE).thenDeleted(T0)).isLive(T0)).isFalse();
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class An_entry_can_be_read {

    @Test
    void until_its_ttl_has_run_out() {
      StoredMessage entry = stored(created(INACTIVITY).thenEntry(DATA, SHORTER));

      assertThat(entry.isReadable(T0.plus(SHORTER).minusNanos(1))).isTrue();
      assertThat(entry.isReadable(T0.plus(SHORTER))).isFalse();
    }

    @Test
    void always_without_one() {
      StoredMessage entry = stored(created(INACTIVITY).thenEntry(DATA, NONE));

      assertThat(entry.isReadable(T0.plus(LONGER))).isTrue();
    }

    @Test
    void but_the_other_messages_never() {
      assertThat(created(NONE).isReadable(T0)).isFalse();
      assertThat(completed(NONE, NONE).isReadable(T0)).isFalse();
      assertThat(stored(created(NONE).thenDeleted(T0)).isReadable(T0)).isFalse();
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Nats_keeps {

    @Test
    void the_first_message_for_the_inactivity_ttl() {
      assertThat(JournalMessage.created(INACTIVITY).serverTtl()).isEqualTo(INACTIVITY);
      assertThat(JournalMessage.created(NONE).serverTtl()).isZero();
    }

    @Test
    void an_entry_for_the_longer_of_its_own_and_the_inactivity_ttl() {
      assertThat(created(INACTIVITY).thenEntry(DATA, SHORTER).serverTtl()).isEqualTo(INACTIVITY);
      assertThat(created(INACTIVITY).thenEntry(DATA, LONGER).serverTtl()).isEqualTo(LONGER);
      assertThat(created(INACTIVITY).thenEntry(DATA, NONE).serverTtl()).isZero();
      assertThat(created(NONE).thenEntry(DATA, SHORTER).serverTtl()).isZero();
    }

    @Test
    void the_completion_for_the_longer_of_the_retention_and_the_inactivity_ttl() {
      assertThat(created(INACTIVITY).thenCompleted(SHORTER, T0).serverTtl()).isEqualTo(INACTIVITY);
      assertThat(created(INACTIVITY).thenCompleted(LONGER, T0).serverTtl()).isEqualTo(LONGER);
      assertThat(created(INACTIVITY).thenCompleted(NONE, T0).serverTtl()).isZero();
      assertThat(created(NONE).thenCompleted(SHORTER, T0).serverTtl()).isZero();
    }

    @Test
    void a_later_completion_for_as_long_as_an_earlier_one() {
      StoredMessage first = completed(INACTIVITY, LONGER);

      JournalMessage second = first.thenCompleted(SHORTER, T0.plusSeconds(20));
      assertThat(second.serverTtl()).isEqualTo(Duration.ofSeconds(40));

      StoredMessage stored = new StoredMessage(8, 7, T0.plusSeconds(20), second);
      assertThat(stored.thenCompleted(SHORTER, T0.plusSeconds(22)).serverTtl())
          .isEqualTo(Duration.ofSeconds(38));
      assertThat(completed(INACTIVITY, NONE).thenCompleted(SHORTER, T0).serverTtl()).isZero();
    }

    @Test
    void a_deletion_for_as_long_as_the_journal_could_have_lived() {
      assertThat(created(INACTIVITY).thenDeleted(T0).serverTtl()).isEqualTo(INACTIVITY);
      assertThat(created(NONE).thenDeleted(T0).serverTtl()).isZero();
      assertThat(completed(INACTIVITY, LONGER).thenDeleted(T0.plusSeconds(20)).serverTtl())
          .isEqualTo(Duration.ofSeconds(40));
      assertThat(completed(INACTIVITY, NONE).thenDeleted(T0).serverTtl()).isZero();
    }
  }

  @Test
  void headers_say_everything_but_the_data() {
    JournalMessage message = created(INACTIVITY).thenEntry(DATA, LONGER);

    JournalMessage read = JournalMessage.from(message.headers(), DATA);

    assertThat(read).isEqualTo(message);
    assertThat(read.kind()).isEqualTo(Kind.ENTRY);
    assertThat(read.start()).isEqualTo(7);
    assertThat(read.deadline()).isEqualTo(T0.plus(INACTIVITY));
  }

  @Test
  void messages_with_the_same_content_are_equal() {
    JournalMessage message = created(INACTIVITY).thenEntry(DATA, LONGER);
    JournalMessage same = created(INACTIVITY).thenEntry(DATA.clone(), LONGER);

    assertThat(same).isEqualTo(message).hasSameHashCodeAs(message).hasToString(message.toString());
  }

  @Test
  void messages_that_differ_in_anything_are_not_equal() {
    JournalMessage message = created(INACTIVITY).thenEntry(DATA, LONGER);

    assertThat(message)
        .isNotEqualTo(created(INACTIVITY).thenEntry(new byte[] {1, 3}, LONGER))
        .isNotEqualTo(created(INACTIVITY).thenEntry(DATA, SHORTER))
        .isNotEqualTo(created(LONGER).thenEntry(DATA, LONGER))
        .isNotEqualTo(created(INACTIVITY).thenCompleted(LONGER, T0));
  }

  @Test
  void a_message_without_data_has_none() {
    JournalMessage message = JournalMessage.created(INACTIVITY);

    assertThat(JournalMessage.from(message.headers(), null).data()).isEmpty();
  }

  @Test
  void the_shortest_and_the_longest_ttl_are_ttls() {
    Duration longest = Duration.ofSeconds(Long.MAX_VALUE);

    assertThat(JournalMessage.created(Duration.ofNanos(1)).inactivity()).hasMillis(1);
    assertThat(JournalMessage.created(longest).headers()).isNotNull();
    assertThat(created(longest).isLive(T0.plus(Duration.ofDays(36_000)))).isTrue();
  }
}
