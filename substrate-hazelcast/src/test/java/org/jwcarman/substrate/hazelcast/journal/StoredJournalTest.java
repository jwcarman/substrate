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
package org.jwcarman.substrate.hazelcast.journal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.stream.LongStream;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

@DisplayNameGeneration(ReplaceUnderscores.class)
class StoredJournalTest {

  private static final long NOW = 1_800_000_000_000L;
  private static final long START = NOW * 1_000_000;
  private static final Duration NONE = Duration.ZERO;
  private static final Duration INACTIVITY = Duration.ofMillis(1_500);
  private static final Duration LONG = Duration.ofHours(1);
  private static final int MANY = 100_000;
  private static final long ANY_SIZE = Long.MAX_VALUE;
  private static final byte[] DATA = {1, 2, 3};
  private static final AppendId OTHER = new AppendId(8, 0);

  private static StoredJournal created(Duration inactivity) {
    return StoredJournal.created(1, inactivity, NOW, Optional.empty());
  }

  /** Appends entries of writer 7, numbered from 0 on. */
  private static StoredJournal withEntries(StoredJournal journal, int count, Duration ttl) {
    StoredJournal result = journal;
    for (int i = 0; i < count; i++) {
      result = result.withEntry(new AppendId(7, i), DATA, ttl, NOW, MANY);
    }
    return result;
  }

  private static List<Long> ids(List<StoredEntry> entries) {
    return entries.stream().map(StoredEntry::id).toList();
  }

  private static List<Long> idsFromTo(long first, long last) {
    return LongStream.rangeClosed(first, last).mapToObj(offset -> START + offset).toList();
  }

  private static List<Long> all(StoredJournal journal, long now) {
    return ids(journal.after(0, now, MANY, ANY_SIZE));
  }

  private static void assertLivesUntil(StoredJournal journal, long end) {
    assertThat(journal.isLive(end - 1)).isTrue();
    assertThat(journal.isLive(end)).isFalse();
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class It_lives {

    @Test
    void for_its_inactivity_ttl_after_it_was_created() {
      assertLivesUntil(created(INACTIVITY), NOW + 1_500);
    }

    @Test
    void for_its_inactivity_ttl_after_an_entry_whatever_the_entrys_ttl() {
      for (Duration ttl : List.of(NONE, Duration.ofMillis(1), LONG)) {
        StoredJournal journal = created(INACTIVITY).withEntry(OTHER, DATA, ttl, NOW + 1_000, MANY);

        assertLivesUntil(journal, NOW + 2_500);
      }
    }

    @Test
    void for_its_retention_after_it_was_completed() {
      StoredJournal journal = created(INACTIVITY).completed(Duration.ofMillis(700), NOW + 100);

      assertLivesUntil(journal, NOW + 800);
      assertThat(journal.isCompleted()).isTrue();
    }

    @Test
    void for_the_latest_retention() {
      StoredJournal journal =
          created(INACTIVITY).completed(LONG, NOW).completed(Duration.ofMillis(10), NOW + 50);

      assertLivesUntil(journal, NOW + 60);
    }

    @Test
    void for_ever_without_a_ttl_or_with_a_huge_one() {
      for (Duration ttl : List.of(NONE, Duration.ofSeconds(Long.MAX_VALUE))) {
        long centuryLater = NOW + Duration.ofDays(36_000).toMillis();

        assertThat(created(ttl).isLive(centuryLater)).isTrue();
        assertThat(created(INACTIVITY).completed(ttl, NOW).isLive(centuryLater)).isTrue();
        assertThat(all(withEntries(created(NONE), 1, ttl), centuryLater)).hasSize(1);
      }
    }

    @Test
    void for_a_millisecond_if_its_ttl_is_shorter() {
      assertLivesUntil(created(Duration.ofNanos(1)), NOW + 1);
    }

    @Test
    void not_after_it_was_deleted() {
      assertThat(created(NONE).deleted(5, NOW).isLive(NOW)).isFalse();
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Hazelcast_keeps_it {

    @Test
    void two_to_three_seconds_longer_than_it_lives() {
      assertThat(created(INACTIVITY).keepFor(NOW)).hasSeconds(4);
      assertThat(created(Duration.ofSeconds(1)).keepFor(NOW)).hasSeconds(3);
      assertThat(created(INACTIVITY).completed(Duration.ofMillis(1), NOW).keepFor(NOW))
          .hasSeconds(3);
    }

    @Test
    void for_ever_if_it_lives_for_ever_or_nearly() {
      assertThat(created(NONE).keepFor(NOW)).isZero();
      assertThat(created(Duration.ofDays(36_000)).keepFor(NOW)).isZero();
    }

    @Test
    void for_a_minute_after_it_was_deleted() {
      assertThat(created(NONE).deleted(5, NOW).keepFor(NOW)).hasMinutes(1);
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Ids {

    @Test
    void start_from_the_time() {
      StoredJournal journal = withEntries(created(NONE), 3, NONE);

      assertThat(journal.start()).isEqualTo(START);
      assertThat(all(journal, NOW)).isEqualTo(idsFromTo(1, 3));
    }

    @Test
    void continue_after_the_journal_before() {
      StoredJournal before = withEntries(created(NONE), 3, NONE).deleted(5, NOW);

      StoredJournal journal = StoredJournal.created(6, NONE, NOW, Optional.of(before));

      assertThat(journal.start()).isEqualTo(START + 4);
      assertThat(all(journal, NOW)).isEmpty();
    }

    @Test
    void are_known_for_the_last_append_of_each_writer() {
      StoredJournal journal = created(NONE).withEntry(OTHER, DATA, NONE, NOW, MANY);
      assertThat(journal.idOf(OTHER)).hasValue(START + 1);

      journal = withEntries(journal, 2_000, NONE);

      assertThat(journal.idOf(OTHER)).hasValue(START + 1);
      assertThat(journal.idOf(new AppendId(7, 1_999))).hasValue(START + 2_001);
      assertThat(journal.idOf(new AppendId(7, 1_998))).isEmpty();
      assertThat(journal.idOf(OTHER.next())).isEmpty();
      assertThat(journal.idOf(AppendId.ofNewWriter())).isEmpty();
      assertThat(journal.completed(LONG, NOW).idOf(OTHER)).hasValue(START + 1);
    }

    @Test
    void of_a_writer_are_forgotten_after_five_minutes() {
      long later = NOW + Duration.ofMinutes(5).toMillis();
      StoredJournal journal = created(NONE).withEntry(OTHER, DATA, NONE, NOW, MANY);

      AppendId append = new AppendId(7, 0);
      assertThat(journal.withEntry(append, DATA, NONE, later - 1, MANY).idOf(OTHER)).isPresent();
      assertThat(journal.withEntry(append, DATA, NONE, later, MANY).idOf(OTHER)).isEmpty();
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Reading {

    @Test
    void forwards_from_any_position() {
      StoredJournal journal = withEntries(created(NONE), 600, NONE);

      for (long after : new long[] {0, 1, 255, 256, 257, 511, 512, 513, 599}) {
        assertThat(ids(journal.after(START + after, NOW, MANY, ANY_SIZE)))
            .isEqualTo(idsFromTo(after + 1, 600));
      }
      assertThat(journal.after(START + 600, NOW, MANY, ANY_SIZE)).isEmpty();
      assertThat(journal.after(Long.MAX_VALUE, NOW, MANY, ANY_SIZE)).isEmpty();
    }

    @Test
    void backwards_from_any_position() {
      StoredJournal journal = withEntries(created(NONE), 600, NONE);

      assertThat(ids(journal.before(Long.MAX_VALUE, NOW, 300, ANY_SIZE)))
          .isEqualTo(idsFromTo(301, 600));
      assertThat(ids(journal.before(START + 301, NOW, 50, ANY_SIZE)))
          .isEqualTo(idsFromTo(251, 300));
      assertThat(ids(journal.before(START + 3, NOW, 50, ANY_SIZE))).isEqualTo(idsFromTo(1, 2));
      assertThat(journal.before(START + 1, NOW, 50, ANY_SIZE)).isEmpty();
    }

    @Test
    void stops_at_a_number_of_entries_or_bytes_but_not_before_the_first() {
      StoredJournal journal = withEntries(created(NONE), 5, NONE);

      assertThat(ids(journal.after(0, NOW, 2, ANY_SIZE))).isEqualTo(idsFromTo(1, 2));
      assertThat(ids(journal.after(0, NOW, MANY, 7))).isEqualTo(idsFromTo(1, 2));
      assertThat(ids(journal.after(0, NOW, MANY, 1))).isEqualTo(idsFromTo(1, 1));
      assertThat(ids(journal.before(Long.MAX_VALUE, NOW, MANY, 7))).isEqualTo(idsFromTo(4, 5));
      assertThat(ids(journal.before(Long.MAX_VALUE, NOW, MANY, 1))).isEqualTo(idsFromTo(5, 5));
    }

    @Test
    void leaves_out_expired_entries() {
      StoredJournal journal =
          withEntries(created(NONE), 300, Duration.ofMillis(10))
              .withEntry(OTHER, DATA, NONE, NOW, MANY);

      assertThat(all(journal, NOW + 9)).hasSize(301);
      assertThat(all(journal, NOW + 10)).containsExactly(START + 301);
      assertThat(ids(journal.before(Long.MAX_VALUE, NOW + 10, 50, ANY_SIZE)))
          .containsExactly(START + 301);
    }

    @Test
    void an_entry_says_when_it_was_stored_and_what_it_holds() {
      StoredEntry entry =
          created(NONE).withEntry(OTHER, DATA, LONG, NOW + 7, MANY).after(0, NOW, 1, 1).getFirst();

      assertThat(entry.time()).isEqualTo(NOW + 7);
      assertThat(entry.data()).isEqualTo(DATA);
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Entries_go {

    @Test
    void when_there_are_too_many() {
      StoredJournal journal = created(NONE);
      for (int i = 1; i <= 3_000; i++) {
        journal = journal.withEntry(new AppendId(8, i), DATA, NONE, NOW, 1_000);

        List<Long> left = all(journal, NOW);
        assertThat(left).hasSizeBetween(Math.min(i, 1_000), 1_255).endsWith(START + i);
      }
    }

    @Test
    void when_all_around_them_have_expired() {
      StoredJournal journal = withEntries(created(NONE), 1_000, Duration.ofMillis(1));
      assertThat(journal.size()).isEqualTo(1_000);

      assertThat(journal.withEntry(OTHER, DATA, NONE, NOW + 1, MANY).size()).isEqualTo(1);
    }

    @Test
    void when_the_journal_is_deleted() {
      StoredJournal journal = withEntries(created(NONE), 300, NONE).deleted(5, NOW);

      assertThat(journal.size()).isZero();
    }
  }

  @Test
  void a_write_leaves_the_journal_before_as_it_was() {
    StoredJournal before = withEntries(created(INACTIVITY), 255, NONE);

    before.withEntry(OTHER, DATA, NONE, NOW + 5, MANY).completed(LONG, NOW).deleted(5, NOW);

    assertThat(all(before, NOW)).isEqualTo(idsFromTo(1, 255));
    assertThat(before.isCompleted()).isFalse();
    assertLivesUntil(before, NOW + 1_500);
  }
}
