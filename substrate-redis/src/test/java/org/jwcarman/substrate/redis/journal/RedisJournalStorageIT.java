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
package org.jwcarman.substrate.redis.journal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.awaitility.Awaitility.await;

import io.lettuce.core.RedisClient;
import io.lettuce.core.XAddArgs;
import io.lettuce.core.api.sync.RedisCommands;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.journal.JournalAlreadyExistsException;
import org.jwcarman.substrate.journal.JournalExpiredException;
import org.jwcarman.substrate.redis.RedisTestContainer;

/** What journals leave in Redis, and what becomes of them when Redis loses some of it. */
@DisplayNameGeneration(ReplaceUnderscores.class)
class RedisJournalStorageIT {

  private static final Duration LONG = Duration.ofHours(1);
  private static final Duration SHORT = Duration.ofMillis(50);

  private static RedisClient client;
  private static RedisCommands<String, String> commands;

  private final RedisJournalSpi journals = new RedisJournalSpi(commands, "storage:", 100_000);
  private final String key = journals.journalKey(UUID.randomUUID().toString());
  private final String record = "{" + key + "}:record";
  private final String entries = "{" + key + "}:entries";

  @BeforeAll
  static void connect() {
    client = RedisTestContainer.client();
    commands = client.connect().sync();
  }

  @AfterAll
  static void disconnect() {
    client.shutdown();
  }

  @Test
  void reads_forwards_past_pages_of_expired_entries() {
    JournalRef journal = journals.create(key, LONG);
    IntStream.rangeClosed(1, 250).forEach(i -> addExpired("1-" + i));
    String living = append(journal, "living", LONG);

    assertThat(ids(journals.readAfter(journal, "0-0"))).containsExactly(living);
  }

  @Test
  void reads_backwards_past_pages_of_expired_entries() {
    JournalRef journal = journals.create(key, LONG);
    String living = append(journal, "living", LONG);
    IntStream.rangeClosed(1, 250).forEach(i -> addExpired("9999999999999-" + i));

    assertThat(ids(journals.readLast(journal, 1))).containsExactly(living);
  }

  @Test
  void reading_forwards_removes_the_expired_entries_it_finds() {
    JournalRef journal = journals.create(key, LONG);
    String living = append(journal, "living", LONG);
    IntStream.rangeClosed(1, 250).forEach(i -> addExpired("9999999999999-" + i));

    assertThat(journals.readAfter(journal, living)).isEmpty();

    assertThat(commands.xlen(entries)).isEqualTo(1);
  }

  @Test
  void reading_backwards_removes_the_expired_entries_it_finds() {
    JournalRef journal = journals.create(key, LONG);
    append(journal, "living", LONG);
    IntStream.rangeClosed(1, 250).forEach(i -> addExpired("9999999999999-" + i));

    journals.readLast(journal, 10);

    assertThat(commands.xlen(entries)).isEqualTo(1);
  }

  @Test
  void reads_work_while_redis_refuses_writes() {
    JournalRef journal = journals.create(key, LONG);
    String living = append(journal, "living", LONG);
    addExpired("9999999999999-1");

    commands.configSet("min-replicas-to-write", "1");
    try {
      assertThat(ids(journals.readAfter(journal, "0-0"))).containsExactly(living);
      assertThat(ids(journals.readLast(journal, 10))).containsExactly(living);
    } finally {
      commands.configSet("min-replicas-to-write", "0");
    }
    assertThat(commands.xlen(entries)).isEqualTo(2);
  }

  @Test
  void a_journal_whose_entries_have_all_been_removed_is_still_there() {
    JournalRef journal = journals.create(key, LONG);
    append(journal, "brief", Duration.ofNanos(1));
    await().until(() -> journals.readLast(journal, 10).isEmpty());

    assertThat(commands.xlen(entries)).isZero();
    assertThat(journals.find(key)).contains(journal);
    String next = append(journal, "next", LONG);
    assertThat(ids(journals.readAfter(journal, "0-0"))).containsExactly(next);
  }

  @Test
  void a_journal_whose_stream_was_evicted_is_gone() {
    JournalRef journal = journals.create(key, LONG);
    append(journal, "lost", LONG);

    commands.del(entries);

    assertIsGone(journal);
    assertThat(journals.readLast(journals.create(key, LONG), 10)).isEmpty();
  }

  @Test
  void a_journal_whose_record_was_evicted_is_gone() {
    JournalRef journal = journals.create(key, LONG);
    append(journal, "lost", LONG);

    commands.del(record);

    assertIsGone(journal);
    assertThat(journals.readLast(journals.create(key, LONG), 10)).isEmpty();
  }

  @Test
  void works_after_the_script_cache_is_flushed() {
    JournalRef journal = journals.create(key, LONG);
    String first = append(journal, "first", LONG);

    commands.scriptFlush();
    String second = append(journal, "second", LONG);

    assertThat(ids(journals.readLast(journal, 10))).containsExactly(first, second);
  }

  @Test
  void a_create_that_is_sent_twice_succeeds() {
    JournalRef journal = new JournalRef(key, "token");
    journals.create(journal, LONG);
    String id = append(journal, "kept", LONG);

    journals.create(journal, LONG);

    assertThat(ids(journals.readLast(journal, 10))).containsExactly(id);
    JournalRef other = new JournalRef(key, "other");
    assertThatExceptionOfType(JournalAlreadyExistsException.class)
        .isThrownBy(() -> journals.create(other, LONG));
  }

  @Test
  void ids_grow_when_a_name_is_reused_at_once() {
    List<String> ids = new ArrayList<>();
    for (int i = 0; i < 2_000; i++) {
      JournalRef journal = journals.create(key, LONG);
      ids.add(append(journal, "entry", LONG));
      journals.delete(journal);
    }

    assertThat(ids).isSortedAccordingTo(journals.idOrder()).doesNotHaveDuplicates();
  }

  @Test
  void both_keys_expire_with_the_journal() {
    JournalRef journal = journals.create(key, LONG);
    append(journal, "one", Duration.ZERO);
    assertThat(List.of(commands.pttl(record), commands.pttl(entries)))
        .allSatisfy(ttl -> assertThat(ttl).isBetween(LONG.toMillis() - 60_000, LONG.toMillis()));

    journals.complete(journal, Duration.ofMinutes(5));
    assertThat(List.of(commands.pttl(record), commands.pttl(entries)))
        .allSatisfy(ttl -> assertThat(ttl).isBetween(240_000L, 300_000L));

    journals.complete(journal, Duration.ZERO);
    assertThat(List.of(commands.pttl(record), commands.pttl(entries))).containsOnly(-1L);
  }

  @Test
  void a_journal_without_an_inactivity_ttl_stays() {
    JournalRef journal = journals.create(key, Duration.ZERO);
    append(journal, "one", LONG);

    assertThat(List.of(commands.pttl(record), commands.pttl(entries))).containsOnly(-1L);
  }

  @Test
  void a_ttl_under_a_millisecond_is_a_ttl() {
    JournalRef journal = journals.create(key, LONG);
    append(journal, "brief", Duration.ofNanos(1));

    await().until(() -> journals.readLast(journal, 10).isEmpty());
  }

  @Test
  void expired_entries_are_removed_by_later_appends() {
    JournalRef journal = journals.create(key, LONG);
    IntStream.range(0, 100).forEach(i -> append(journal, "brief " + i, SHORT));
    // Not by reading, which would remove them.
    await().pollDelay(SHORT.multipliedBy(4)).until(() -> true);

    IntStream.range(0, 100).forEach(i -> append(journal, "living " + i, LONG));

    assertThat(commands.xlen(entries)).isEqualTo(100);
  }

  @Test
  void the_oldest_entries_go_once_there_are_too_many() {
    var small = new RedisJournalSpi(commands, "storage:", 100);
    JournalRef journal = small.create(key, LONG);

    for (int i = 0; i < 1_000; i++) {
      small.append(journal, new byte[] {1}, LONG);
    }

    // Redis removes them by the hundred or so.
    assertThat(commands.xlen(entries)).isBetween(100L, 300L);
  }

  @Test
  void does_not_touch_a_journal_of_an_earlier_version() {
    commands.xadd(key, Map.of("data", "b2xk", "timestamp", "2026-01-01T00:00:00Z"));
    commands.set(key + ":completed", "true");

    assertThat(journals.find(key)).isEmpty();
    JournalRef journal = journals.create(key, LONG);

    assertThat(journals.readLast(journal, 10)).isEmpty();
    assertThat(journals.isComplete(journal)).isFalse();
    journals.delete(journal);
    assertThat(commands.exists(key, key + ":completed")).isEqualTo(2);
  }

  private void addExpired(String id) {
    commands.xadd(entries, new XAddArgs().id(id), "data", "", "expires", "1");
  }

  private void assertIsGone(JournalRef journal) {
    byte[] data = {1};
    assertThat(journals.find(key)).isEmpty();
    assertThatExceptionOfType(JournalExpiredException.class)
        .isThrownBy(() -> journals.readAfter(journal, "0-0"));
    assertThatExceptionOfType(JournalExpiredException.class)
        .isThrownBy(() -> journals.readLast(journal, 1));
    assertThatExceptionOfType(JournalExpiredException.class)
        .isThrownBy(() -> journals.append(journal, data, LONG));
    assertThatExceptionOfType(JournalExpiredException.class)
        .isThrownBy(() -> journals.complete(journal, LONG));
    assertThatExceptionOfType(JournalExpiredException.class)
        .isThrownBy(() -> journals.isComplete(journal));
  }

  private String append(JournalRef journal, String text, Duration ttl) {
    return journals.append(journal, text.getBytes(StandardCharsets.UTF_8), ttl);
  }

  private static List<String> ids(List<RawJournalEntry> read) {
    return read.stream().map(RawJournalEntry::id).toList();
  }
}
