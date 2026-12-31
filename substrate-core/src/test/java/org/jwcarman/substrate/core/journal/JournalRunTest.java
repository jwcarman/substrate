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

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;

@DisplayNameGeneration(ReplaceUnderscores.class)
class JournalRunTest {

  private static final Duration KEEP_FOR = Duration.ofSeconds(5);
  private static final long LATER = KEEP_FOR.toNanos();
  private static final long MAX_BYTES = 100;

  @Test
  void an_empty_run_has_nothing_after_its_start() {
    var run = ordered("5");

    assertThat(run.position()).isEqualTo("5");
    assertThat(after(run, "5")).contains(List.of());
    assertThat(run.nanosUntilTrim(0)).isEmpty();
  }

  @Test
  void a_run_from_the_beginning_starts_at_null() {
    var run = ordered(null);
    run.add(entries(1, 2), 0);

    assertThat(after(run, null)).contains(List.of("1", "2"));
    assertThat(after(run, "1")).contains(List.of("2"));
  }

  @Test
  void entries_after_one_in_the_run() {
    var run = unordered("5");
    run.add(entries(6, 7), 0);
    run.add(entries(8), 0);

    assertThat(run.position()).isEqualTo("8");
    assertThat(after(run, "6")).contains(List.of("7", "8"));
    assertThat(after(run, "5")).contains(List.of("6", "7", "8"));
  }

  @Test
  void a_position_between_entries_needs_the_order() {
    var ordered = ordered("5");
    ordered.add(entries(6, 9), 0);
    var unordered = unordered("5");
    unordered.add(entries(6, 9), 0);

    assertThat(after(ordered, "7")).contains(List.of("9"));
    assertThat(after(unordered, "7")).isEmpty();
  }

  @Test
  void a_position_past_the_run_has_nothing_yet() {
    var run = ordered("5");
    run.add(entries(6), 0);

    assertThat(after(run, "12")).contains(List.of());
    assertThat(after(ordered(null), "12")).contains(List.of());
  }

  @Test
  void a_position_before_the_run_is_unknown() {
    var run = ordered("5");
    run.add(entries(6), 0);

    assertThat(after(run, "4")).isEmpty();
    assertThat(after(run, null)).isEmpty();
  }

  @Test
  void trimming_moves_the_start() {
    var run = ordered("5");
    run.add(entries(6), 0);
    run.add(entries(7), 10);

    run.trim(LATER);

    assertThat(after(run, "5")).isEmpty();
    assertThat(after(run, "6")).contains(List.of("7"));
    assertThat(run.nanosUntilTrim(LATER)).hasValue(10);

    run.trim(LATER + 10);

    assertThat(run.position()).isEqualTo("7");
    assertThat(after(run, "6")).isEmpty();
    assertThat(after(run, "7")).contains(List.of());
    assertThat(run.nanosUntilTrim(LATER + 10)).isEmpty();
  }

  @Test
  void the_size_limit_keeps_the_newest_entry() {
    var run = ordered("5");

    run.add(List.of(entry(6, 80), entry(7, 20)), 0);
    assertThat(after(run, "5")).contains(List.of("6", "7"));

    run.add(List.of(entry(8, 500)), 0);
    assertThat(after(run, "7")).contains(List.of("8"));
    assertThat(after(run, "6")).isEmpty();

    run.add(List.of(entry(9, 1)), 0);
    assertThat(after(run, "8")).contains(List.of("9"));
    assertThat(after(run, "7")).isEmpty();
  }

  @Test
  void only_an_empty_ordered_run_starts_earlier() {
    var run = ordered("9");

    assertThat(run.startEarlier("9")).isFalse();
    assertThat(run.startEarlier("10")).isFalse();
    assertThat(run.startEarlier("5")).isTrue();
    assertThat(run.position()).isEqualTo("5");
    assertThat(run.startEarlier(null)).isTrue();
    assertThat(run.position()).isNull();
    assertThat(run.startEarlier("5")).isFalse();

    run.add(entries(6), 0);
    assertThat(run.startEarlier(null)).isFalse();
    assertThat(unordered("9").startEarlier("5")).isFalse();
  }

  @Test
  void the_newest_entry_is_one_it_holds() {
    var run = ordered("5");
    assertThat(run.newest()).isEmpty();

    run.add(entries(6, 7), 0);
    assertThat(run.newest()).contains("7");

    run.trim(LATER);
    assertThat(run.newest()).isEmpty();
  }

  private static JournalRun ordered(String start) {
    return new JournalRun(start, Comparator.comparingInt(Integer::parseInt), KEEP_FOR, MAX_BYTES);
  }

  private static JournalRun unordered(String start) {
    return new JournalRun(start, null, KEEP_FOR, MAX_BYTES);
  }

  private static Optional<List<String>> after(JournalRun run, String id) {
    return run.after(id).map(found -> found.stream().map(RawJournalEntry::id).toList());
  }

  private static List<RawJournalEntry> entries(int... ids) {
    return IntStream.of(ids).mapToObj(id -> entry(id, 1)).toList();
  }

  private static RawJournalEntry entry(int id, int bytes) {
    return new RawJournalEntry(String.valueOf(id), "key", new byte[bytes], Instant.EPOCH);
  }
}
