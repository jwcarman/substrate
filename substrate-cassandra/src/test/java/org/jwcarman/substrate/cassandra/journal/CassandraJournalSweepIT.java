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
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.awaitility.Awaitility.await;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.DriverTimeoutException;
import com.datastax.oss.driver.api.core.cql.BatchStatement;
import com.datastax.oss.driver.api.core.cql.BoundStatement;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.cassandra.CassandraTestContainer;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;

@DisplayNameGeneration(ReplaceUnderscores.class)
class CassandraJournalSweepIT {

  private static final Duration LONG = Duration.ofHours(1);
  private static final Duration SHORT = Duration.ofSeconds(1);

  private static CqlSession session;

  private Tampering tampering;
  private CassandraJournalSpi spi;
  private String key;

  @BeforeAll
  static void open() {
    session = CassandraTestContainer.session();
    create(session);
  }

  private static CassandraJournalSpi create(CqlSession session) {
    return new CassandraJournalSpi(session, "", "sweeping", true, Duration.ofMillis(200));
  }

  @AfterAll
  static void close() {
    session.close();
  }

  @BeforeEach
  void setUp() {
    session.execute("TRUNCATE sweeping_cleanup");
    tampering = new Tampering(session);
    spi = create(tampering.session());
    key = "sweep:" + UUID.randomUUID();
  }

  private static String append(CassandraJournalSpi spi, JournalRef journal, Duration ttl) {
    return spi.append(journal, new byte[] {1}, ttl);
  }

  private static long entries(String key) {
    return session
        .execute("SELECT count(*) FROM sweeping WHERE key = ? AND n > 0", key)
        .one()
        .getLong(0);
  }

  private static List<String> listed() {
    return session.execute("SELECT key FROM sweeping_cleanup").all().stream()
        .map(row -> row.getString(0))
        .toList();
  }

  /** What a journal leaves that ended long ago, and whose state is gone. */
  private static void leftover(String key) {
    long start = (System.currentTimeMillis() - 7_200_000) * 1_000_000;
    list(key, start);
    session.execute(
        "INSERT INTO sweeping (key, n, time, expires, data) VALUES (?, ?, 1, 0, 0x01)",
        key,
        start + 1);
  }

  private static void list(String key, long start) {
    session.execute(
        "INSERT INTO sweeping_cleanup (shard, key, start) VALUES (?, ?, ?)",
        Math.floorMod(key.hashCode(), 16),
        key,
        start);
  }

  @Test
  void entries_without_a_ttl_go_once_the_journal_has_ended() {
    JournalRef journal = spi.create(key, SHORT);
    append(spi, journal, Duration.ZERO);
    append(spi, journal, LONG);
    assertThat(spi.sweep(10)).isZero();
    assertThat(entries(key)).isEqualTo(2);

    await().until(() -> spi.find(key).isEmpty());

    assertThat(spi.sweep(10)).isEqualTo(1);
    assertThat(entries(key)).isZero();
    assertThat(listed()).isEmpty();
    assertThat(spi.sweep(10)).isZero();
  }

  @Test
  void a_completed_journal_goes_after_its_retention() {
    JournalRef journal = spi.create(key, LONG);
    append(spi, journal, Duration.ZERO);
    spi.complete(journal, SHORT);
    assertThat(spi.sweep(10)).isZero();

    await().until(() -> spi.find(key).isEmpty());

    assertThat(spi.sweep(10)).isEqualTo(1);
    assertThat(entries(key)).isZero();
  }

  @Test
  void a_deleted_journal_leaves_the_list() {
    JournalRef journal = spi.create(key, LONG);
    append(spi, journal, Duration.ZERO);
    spi.delete(journal);

    assertThat(spi.sweep(10)).isEqualTo(1);
    assertThat(listed()).isEmpty();
  }

  @Test
  void what_is_left_of_a_forgotten_journal_goes() {
    leftover(key);

    assertThat(spi.sweep(10)).isEqualTo(1);
    assertThat(entries(key)).isZero();
  }

  @Test
  void a_new_journal_with_the_name_keeps_its_entries() {
    leftover(key);
    JournalRef journal = spi.create(key, LONG);
    String id = append(spi, journal, Duration.ZERO);
    assertThat(listed()).hasSize(2);

    assertThat(spi.sweep(10)).isEqualTo(1);

    assertThat(entries(key)).isEqualTo(1);
    assertThat(spi.readAfter(journal, "0")).extracting(RawJournalEntry::id).containsExactly(id);
    assertThat(listed()).containsExactly(key);
  }

  @Test
  void a_new_journal_that_is_not_young_any_more_keeps_its_entries_too() {
    leftover(key);
    append(spi, spi.create(key, LONG), LONG);
    long start = (System.currentTimeMillis() - 600_000) * 1_000_000;
    session.execute(
        "UPDATE sweeping SET start = ?, last = ? WHERE key = ? AND n = 0 IF kind = 'LIVE'",
        start,
        start + 1,
        key);
    session.execute(
        "INSERT INTO sweeping (key, n, time, expires, data) VALUES (?, ?, 1, 0, 0x01)",
        key,
        start + 1);
    assertThat(entries(key)).isEqualTo(3);

    assertThat(spi.sweep(10)).isEqualTo(1);

    assertThat(entries(key)).isEqualTo(2);
  }

  @Test
  void the_old_entries_go_even_if_the_name_is_used_again_during_the_sweep() {
    JournalRef old = spi.create(key, SHORT);
    append(spi, old, Duration.ZERO);
    await().until(() -> spi.find(key).isEmpty());
    CassandraJournalSpi other = create(session);
    tampering.onChanges((statement, cassandra) -> {
      append(other, other.create(key, LONG), LONG);
      return cassandra.apply(statement);
    });

    spi.sweep(10);
    spi.sweep(10);

    assertThat(entries(key)).isEqualTo(1);
    assertThat(listed()).isEmpty();
  }

  /** It is put on the list just before it is stored. */
  @Test
  void a_journal_that_is_about_to_be_created_stays_on_the_list() {
    list(key, System.currentTimeMillis() * 1_000_000);

    assertThat(spi.sweep(10)).isZero();
    assertThat(listed()).containsExactly(key);
  }

  @Test
  void a_journal_that_cannot_be_removed_does_not_hold_up_the_others() {
    List<String> keys = Stream.of("a", "b", "c").map(name -> key + name).toList();
    keys.forEach(CassandraJournalSweepIT::leftover);
    tampering.always(
        statement ->
            statement instanceof BoundStatement bound
                && bound.getPreparedStatement().getQuery().startsWith("DELETE FROM sweeping WHERE")
                && (key + "b").equals(bound.getString("key")),
        (_, _) -> {
          throw new DriverTimeoutException("test");
        });

    assertThat(spi.sweep(10)).isEqualTo(2);
    assertThat(listed()).containsExactly(key + "b");
  }

  @Test
  void a_sweep_ends_when_nothing_works() {
    IntStream.range(0, 5).forEach(i -> leftover(key + i));
    tampering.always(
        statement ->
            statement instanceof BoundStatement bound
                && bound.getPreparedStatement().getQuery().startsWith("DELETE"),
        (_, _) -> {
          throw new DriverTimeoutException("test");
        });

    assertThatExceptionOfType(DriverTimeoutException.class).isThrownBy(() -> spi.sweep(10));
    assertThat(listed()).hasSize(5);
  }

  @Test
  void no_more_are_looked_at_than_asked_for() {
    IntStream.range(0, 5).forEach(i -> leftover(key + i));

    assertThat(spi.sweep(2)).isEqualTo(2);
    assertThat(listed()).hasSize(3);
    assertThat(spi.sweep(2)).isEqualTo(2);
    assertThat(spi.sweep(2)).isEqualTo(1);
    assertThat(listed()).isEmpty();
  }

  @Test
  void journals_that_live_do_not_keep_the_sweep_from_others() {
    for (int i = 0; i < 6; i++) {
      append(spi, spi.create(key + "live" + i, LONG), Duration.ZERO);
    }
    leftover(key);

    int removed = IntStream.range(0, 8).map(_ -> spi.sweep(1)).sum();

    assertThat(removed).isEqualTo(1);
    assertThat(listed()).hasSize(6).doesNotContain(key);
  }

  @Test
  void two_processes_can_sweep_at_once() throws Exception {
    IntStream.range(0, 30).forEach(i -> leftover(key + i));
    JournalRef journal = spi.create(key, LONG);
    append(spi, journal, Duration.ZERO);
    try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Future<Integer>> sweeps =
          Stream.of(spi, create(session))
              .map(each -> threads.submit(() -> each.sweep(100)))
              .toList();
      for (Future<Integer> sweep : sweeps) {
        sweep.get();
      }
    }

    assertThat(listed()).containsExactly(key);
    assertThat(spi.readAfter(journal, "0")).hasSize(1);
  }

  @Test
  void journals_with_ttls_are_never_listed() {
    JournalRef journal = spi.create(key, LONG);
    append(spi, journal, LONG);
    spi.complete(journal, LONG);

    assertThat(listed()).isEmpty();
  }

  @Test
  void a_journal_is_listed_once_and_before_its_first_entry_without_a_ttl() {
    JournalRef journal = spi.create(key, LONG);
    tampering.statements().clear();

    append(spi, journal, Duration.ZERO);
    append(spi, journal, Duration.ZERO);

    assertThat(tampering.statements()).hasSize(3);
    assertThat(tampering.statements().getFirst()).isInstanceOf(BoundStatement.class);
    assertThat(tampering.statements().subList(1, 3)).hasOnlyElementsOfType(BatchStatement.class);
  }

  @Test
  void ttls_that_cassandra_refuses_need_the_list() {
    Duration tooLong = Duration.ofDays(30 * 365);
    spi.create(key + "inactivity", tooLong);
    append(spi, spi.create(key + "entry", LONG), tooLong);
    spi.complete(spi.create(key + "retention", LONG), tooLong);

    assertThat(listed())
        .containsExactlyInAnyOrder(key + "inactivity", key + "entry", key + "retention");
  }
}
