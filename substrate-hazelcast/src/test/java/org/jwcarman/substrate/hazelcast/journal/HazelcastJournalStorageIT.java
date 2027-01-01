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
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.awaitility.Awaitility.await;

import com.hazelcast.map.IMap;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.hazelcast.AbstractHazelcastIT;
import org.jwcarman.substrate.hazelcast.journal.JournalProcessor.Outcome;
import org.jwcarman.substrate.hazelcast.journal.JournalProcessor.Status;

/** What the contract doesn't say: how journals are stored, and what Hazelcast does with them. */
@DisplayNameGeneration(ReplaceUnderscores.class)
class HazelcastJournalStorageIT extends AbstractHazelcastIT {

  private static final String MAP = "storage-journals";
  private static final Duration LONG = Duration.ofHours(1);
  private static final Duration NONE = Duration.ZERO;

  private HazelcastJournalSpi spi;
  private IMap<String, StoredJournal> map;
  private String key;

  @BeforeAll
  static void configure() {
    JournalMap.configure(hazelcast, MAP);
  }

  @BeforeEach
  void setUp() {
    spi = spi(100_000);
    map = hazelcast.getMap(MAP);
    map.clear();
    key = spi.journalKey(UUID.randomUUID().toString());
  }

  private static HazelcastJournalSpi spi(int maxEntries) {
    return new HazelcastJournalSpi(hazelcast, "storage:", MAP, maxEntries);
  }

  private static List<String> appendMany(
      HazelcastJournalSpi spi, JournalRef journal, int count, byte[] data, Duration ttl) {
    return IntStream.range(0, count).mapToObj(_ -> spi.append(journal, data, ttl)).toList();
  }

  private static List<String> ids(List<RawJournalEntry> entries) {
    return entries.stream().map(RawJournalEntry::id).toList();
  }

  private List<String> readAll(JournalRef journal) {
    return Stream.iterate(
            spi.readAfter(journal, "0"),
            page -> !page.isEmpty(),
            page -> spi.readAfter(journal, page.getLast().id()))
        .flatMap(List::stream)
        .map(RawJournalEntry::id)
        .toList();
  }

  @Test
  void a_journals_key_has_the_prefix() {
    assertThat(spi.journalKey("name")).isEqualTo("storage:name");
  }

  @Test
  void an_append_sent_twice_is_stored_once() {
    JournalRef journal = spi.create(key, LONG);
    long start = Long.parseLong(journal.token());
    AppendProcessor append =
        new AppendProcessor(start, AppendId.ofNewWriter(), new byte[] {1}, LONG, 10_000);

    Outcome first = map.executeOnKey(key, append);
    appendMany(spi, journal, 1_000, new byte[] {2}, LONG);
    Outcome second = map.executeOnKey(key, append);

    assertThat(second).isEqualTo(first);
    assertThat(readAll(journal)).hasSize(1_001).startsWith(Long.toString(first.value()));
  }

  @Test
  void an_append_sent_again_after_the_end_is_still_done() {
    JournalRef journal = spi.create(key, LONG);
    long start = Long.parseLong(journal.token());
    AppendProcessor append =
        new AppendProcessor(start, AppendId.ofNewWriter(), new byte[] {1}, LONG, 100);
    Outcome first = map.executeOnKey(key, append);

    spi.complete(journal, LONG);

    assertThat(map.executeOnKey(key, append)).isEqualTo(first);
  }

  @Test
  void a_create_sent_twice_succeeds() {
    CreateProcessor create = new CreateProcessor(42, LONG);

    Outcome first = map.executeOnKey(key, create);
    Outcome second = map.executeOnKey(key, create);

    assertThat(first.status()).isEqualTo(Status.DONE);
    assertThat(second).isEqualTo(first);
  }

  @Test
  void a_delete_sent_twice_has_deleted() {
    long start = Long.parseLong(spi.create(key, LONG).token());
    DeleteProcessor delete = new DeleteProcessor(start, 42);

    assertThat(map.executeOnKey(key, delete)).isTrue();
    assertThat(map.executeOnKey(key, delete)).isTrue();
    assertThat(map.executeOnKey(key, new DeleteProcessor(start, 43))).isFalse();
  }

  @Test
  void a_name_used_again_at_once_continues_higher() {
    List<String> ids = new ArrayList<>();
    List<String> tokens = new ArrayList<>();
    for (int i = 0; i < 200; i++) {
      JournalRef journal = spi.create(key, LONG);
      tokens.add(journal.token());
      ids.add(spi.append(journal, new byte[] {1}, LONG));
      ids.add(spi.append(journal, new byte[] {2}, LONG));
      spi.delete(journal);
    }

    assertThat(ids).isSortedAccordingTo(spi.idOrder()).doesNotHaveDuplicates();
    assertThat(tokens).doesNotHaveDuplicates();
  }

  @ParameterizedTest
  @ValueSource(longs = {300, 1_000, 1_500})
  void short_ttls_do_not_end_early(long ttl) throws InterruptedException {
    for (int i = 0; i < 4; i++) {
      String name = key + i;
      long before = System.nanoTime();
      spi.create(name, Duration.ofMillis(ttl));
      long after = System.nanoTime();

      long livedUntil = before;
      while (spi.find(name).isPresent()) {
        livedUntil = System.nanoTime();
        Thread.sleep(5);
      }

      assertThat(Duration.ofNanos(livedUntil - before)).isGreaterThan(Duration.ofMillis(ttl - 50));
      assertThat(Duration.ofNanos(livedUntil - after)).isLessThan(Duration.ofMillis(ttl + 100));
    }
  }

  @Test
  void the_application_can_use_its_array_again() {
    JournalRef journal = spi.create(key, LONG);
    byte[] data = {1};
    spi.append(journal, data, LONG);

    data[0] = 9;

    assertThat(spi.readAfter(journal, "0").getFirst().data()).containsExactly(1);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1})
  void the_last_none_are_none(int count) {
    JournalRef journal = spi.create(key, LONG);
    spi.append(journal, new byte[] {1}, LONG);

    assertThat(spi.readLast(journal, count)).isEmpty();
  }

  @Test
  void a_page_holds_at_most_a_megabyte() {
    JournalRef journal = spi.create(key, LONG);
    List<String> ids = appendMany(spi, journal, 20, new byte[300_000], LONG);

    assertThat(ids(spi.readAfter(journal, "0"))).isEqualTo(ids.subList(0, 3));
    assertThat(readAll(journal)).isEqualTo(ids);
    assertThat(ids(spi.readLast(journal, 10))).isEqualTo(ids.subList(10, 20));
  }

  @Test
  void a_page_holds_at_most_a_thousand_entries() {
    JournalRef journal = spi.create(key, LONG);
    List<String> ids = appendMany(spi, journal, 2_500, new byte[] {1}, LONG);

    assertThat(ids(spi.readAfter(journal, "0"))).isEqualTo(ids.subList(0, 1_000));
    assertThat(readAll(journal)).isEqualTo(ids);
    assertThat(ids(spi.readLast(journal, Integer.MAX_VALUE))).isEqualTo(ids);
  }

  @Test
  void an_entry_larger_than_a_page_is_read() {
    JournalRef journal = spi.create(key, LONG);
    byte[] large = "x".repeat(3_000_000).getBytes(StandardCharsets.UTF_8);
    spi.append(journal, large, LONG);

    assertThat(spi.readAfter(journal, "0").getFirst().data()).isEqualTo(large);
    assertThat(spi.readLast(journal, 1).getFirst().data()).isEqualTo(large);
  }

  @Test
  void the_oldest_entries_go_when_the_journal_is_full() {
    HazelcastJournalSpi small = spi(1_000);
    JournalRef journal = small.create(key, LONG);

    List<String> ids = appendMany(small, journal, 3_000, new byte[] {1}, LONG);

    List<String> left = readAll(journal);
    assertThat(left).hasSizeBetween(1_000, 1_255);
    assertThat(left).isEqualTo(ids.subList(3_000 - left.size(), 3_000));
  }

  @Test
  void expired_entries_are_dropped() throws InterruptedException {
    JournalRef journal = spi.create(key, LONG);
    appendMany(spi, journal, 1_000, new byte[] {1}, Duration.ofMillis(1));
    Thread.sleep(5);

    String id = spi.append(journal, new byte[] {2}, NONE);

    assertThat(map.get(key).size()).isLessThanOrEqualTo(256);
    assertThat(readAll(journal)).containsExactly(id);
  }

  @Test
  void hazelcast_removes_an_expired_journal() {
    spi.create(key, Duration.ofSeconds(1));
    assertThat(map.size()).isPositive(); // It also counts expired journals of other tests.

    await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(map.size()).isZero());
  }

  @Test
  void a_sweep_has_nothing_to_do() {
    spi.create(key, Duration.ofMillis(1));

    assertThat(spi.sweep(100)).isZero();
  }

  @Test
  void an_id_in_another_format_is_refused() {
    Comparator<String> order = spi.idOrder();

    assertThat(List.of("", "$", "-1", "not-an-id"))
        .allSatisfy(
            id -> assertThatIllegalArgumentException().isThrownBy(() -> order.compare(id, id)));
  }
}
