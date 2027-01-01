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
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.awaitility.Awaitility.await;

import com.datastax.oss.driver.api.core.ConsistencyLevel;
import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.DriverException;
import com.datastax.oss.driver.api.core.DriverTimeoutException;
import com.datastax.oss.driver.api.core.NoNodeAvailableException;
import com.datastax.oss.driver.api.core.cql.BatchStatement;
import com.datastax.oss.driver.api.core.cql.BoundStatement;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.Statement;
import com.datastax.oss.driver.api.core.servererrors.ReadFailureException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.cassandra.CassandraTestContainer;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.journal.JournalAlreadyExistsException;
import org.jwcarman.substrate.journal.JournalExpiredException;

@DisplayNameGeneration(ReplaceUnderscores.class)
class CassandraJournalStorageIT {

  private static final Duration LONG = Duration.ofHours(1);
  private static final Duration SHORT = Duration.ofSeconds(1);
  private static final String START = "0";

  private static CqlSession session;
  private static CassandraJournalSpi other;

  private Tampering tampering;
  private CassandraJournalSpi spi;
  private String key;

  @BeforeAll
  static void open() {
    session = CassandraTestContainer.session();
    other = new CassandraJournalSpi(session, "", "storage", true);
  }

  @AfterAll
  static void close() {
    session.close();
  }

  @BeforeEach
  void setUp() {
    tampering = new Tampering(session);
    spi =
        new CassandraJournalSpi(tampering.session(), "", "storage", false, Duration.ofMillis(200));
    key = "storage:" + UUID.randomUUID();
  }

  private static String append(CassandraJournalSpi spi, JournalRef journal) {
    return spi.append(journal, new byte[] {1}, LONG);
  }

  private static List<String> ids(JournalRef journal) {
    return readAll(journal).stream().map(RawJournalEntry::id).toList();
  }

  private static List<RawJournalEntry> readAll(JournalRef journal) {
    List<RawJournalEntry> all = new ArrayList<>();
    List<RawJournalEntry> part = other.readAfter(journal, START);
    while (!part.isEmpty()) {
      all.addAll(part);
      part = other.readAfter(journal, part.getLast().id());
    }
    return all;
  }

  private static DriverException timeout() {
    return new DriverTimeoutException("test");
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Changes_whose_outcome_is_not_known {

    @Test
    void an_append_whose_answer_is_lost_is_stored_once() {
      JournalRef journal = spi.create(key, LONG);
      tampering.onChanges((statement, cassandra) -> {
        cassandra.apply(statement);
        throw timeout();
      });

      String id = append(spi, journal);

      assertThat(ids(journal)).containsExactly(id);
    }

    @Test
    void an_append_that_arrives_after_its_timeout_is_stored_once() {
      JournalRef journal = spi.create(key, LONG);
      AtomicReference<Statement<?>> late = new AtomicReference<>();
      tampering.onChanges(
          (statement, _) -> {
            late.set(statement);
            throw timeout();
          },
          (statement, cassandra) -> {
            var answer = cassandra.apply(statement);
            cassandra.apply(late.get());
            return answer;
          });

      String id = append(spi, journal);
      String next = append(spi, journal);

      assertThat(ids(journal)).containsExactly(id, next);
    }

    @Test
    void a_lost_answer_is_recognised_after_others_have_appended() {
      JournalRef journal = spi.create(key, LONG);
      tampering.onChanges((statement, cassandra) -> {
        cassandra.apply(statement);
        append(other, journal);
        throw timeout();
      });

      String id = append(spi, journal);

      assertThat(ids(journal)).hasSize(2).startsWith(id);
    }

    @Test
    void an_append_that_was_not_made_is_made_after_those_of_others() {
      JournalRef journal = spi.create(key, LONG);
      tampering.onChanges((_, _) -> {
        append(other, journal);
        throw timeout();
      });

      String id = append(spi, journal);

      assertThat(ids(journal)).hasSize(2).endsWith(id);
    }

    @Test
    void a_create_whose_answer_is_lost_succeeds() {
      tampering.onChanges((statement, cassandra) -> {
        cassandra.apply(statement);
        append(other, other.find(key).orElseThrow());
        throw timeout();
      });

      JournalRef journal = spi.create(key, LONG);

      assertThat(other.find(key)).contains(journal);
    }

    @Test
    void a_delete_whose_answer_is_lost_succeeds() {
      JournalRef journal = spi.create(key, LONG);
      tampering.onChanges((statement, cassandra) -> {
        cassandra.apply(statement);
        throw timeout();
      });

      assertThat(spi.delete(journal)).isTrue();
    }

    @Test
    void an_append_gives_up_in_the_end() {
      JournalRef journal = spi.create(key, LONG);
      tampering.always(
          BatchStatement.class::isInstance,
          (_, _) -> {
            throw timeout();
          });

      assertThatExceptionOfType(DriverTimeoutException.class)
          .isThrownBy(() -> append(spi, journal));
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Several_processes {

    @Test
    void that_append_at_once_lose_nothing() throws Exception {
      List<CassandraJournalSpi> processes =
          IntStream.range(0, 4)
              .mapToObj(_ -> new CassandraJournalSpi(session, "", "storage", false))
              .toList();
      JournalRef journal = other.create(key, LONG);
      AtomicBoolean done = new AtomicBoolean();
      try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
        Future<List<String>> reader = threads.submit(() -> follow(journal, done));
        List<Future<List<String>>> writers = new ArrayList<>();
        for (CassandraJournalSpi process : processes) {
          for (int thread = 0; thread < 2; thread++) {
            writers.add(
                threads.submit(
                    () -> IntStream.range(0, 25).mapToObj(_ -> append(process, journal)).toList()));
          }
        }
        List<String> written = new ArrayList<>();
        for (Future<List<String>> writer : writers) {
          written.addAll(writer.get());
        }
        done.set(true);

        assertThat(ids(journal)).hasSize(200).containsExactlyInAnyOrderElementsOf(written);
        assertThat(reader.get()).isEqualTo(ids(journal));
      }
    }

    private List<String> follow(JournalRef journal, AtomicBoolean done) {
      List<String> seen = new ArrayList<>();
      String position = START;
      boolean last = false;
      while (!last) {
        last = done.get();
        for (RawJournalEntry entry : other.readAfter(journal, position)) {
          position = entry.id();
          seen.add(position);
        }
      }
      return seen;
    }

    @Test
    void that_append_slowly_do_not_take_a_live_journal_for_dead() {
      JournalRef journal = spi.create(key, Duration.ofSeconds(2));
      tampering.onChanges((statement, cassandra) -> {
        for (int i = 0; i < 3; i++) {
          LockSupport.parkNanos(Duration.ofSeconds(1).toNanos());
          append(other, journal);
        }
        return cassandra.apply(statement);
      });

      String id = append(spi, journal);

      assertThat(ids(journal)).hasSize(4).endsWith(id);
    }

    @Test
    void that_remember_an_old_deadline_ask_again() {
      JournalRef journal = spi.create(key, Duration.ofSeconds(2));
      for (int i = 0; i < 3; i++) {
        LockSupport.parkNanos(Duration.ofSeconds(1).toNanos());
        append(other, journal);
      }

      String id = append(spi, journal);

      assertThat(ids(journal)).hasSize(4).endsWith(id);
    }

    @Test
    void find_out_that_a_journal_has_ended() {
      JournalRef journal = spi.create(key, LONG);
      append(spi, journal);

      other.delete(journal);

      assertThatExceptionOfType(JournalExpiredException.class)
          .isThrownBy(() -> append(spi, journal));
      assertThatExceptionOfType(JournalExpiredException.class)
          .isThrownBy(() -> spi.readAfter(journal, START));
    }

    @Test
    void find_out_that_a_journal_was_deleted_during_a_read() {
      JournalRef journal = spi.create(key, LONG);
      append(spi, journal);
      tampering.always(
          statement ->
              statement instanceof BoundStatement bound
                  && bound.getPreparedStatement().getQuery().contains("ORDER BY"),
          (statement, cassandra) -> {
            other.delete(journal);
            return cassandra.apply(statement);
          });

      assertThatExceptionOfType(JournalExpiredException.class)
          .isThrownBy(() -> spi.readAfter(journal, START));
    }

    @Test
    void add_nothing_to_a_journal_that_is_forgotten() {
      JournalRef journal = spi.create(key, LONG);
      append(spi, journal);
      assertThat(
              session
                  .execute("DELETE FROM storage WHERE key = ? AND n = 0 IF EXISTS", key)
                  .wasApplied())
          .isTrue();
      long before = rows(key);

      assertThatExceptionOfType(JournalExpiredException.class)
          .isThrownBy(() -> append(spi, journal));
      assertThat(rows(key)).isEqualTo(before);
    }

    @Test
    void that_want_a_dead_journals_name() throws Exception {
      for (int round = 0; round < 20; round++) {
        String name = key + round;
        other.delete(other.create(name, LONG));
        List<Optional<JournalRef>> created = new ArrayList<>();
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
          List<Future<Optional<JournalRef>>> creators =
              Stream.of(spi, other)
                  .map(each -> threads.submit(() -> tryCreate(each, name)))
                  .toList();
          for (Future<Optional<JournalRef>> creator : creators) {
            created.add(creator.get());
          }
        }

        List<JournalRef> winners = created.stream().flatMap(Optional::stream).toList();
        assertThat(winners).hasSize(1);
        assertThat(append(other, winners.getFirst())).isNotEmpty();
      }
    }

    private Optional<JournalRef> tryCreate(CassandraJournalSpi spi, String name) {
      try {
        return Optional.of(spi.create(name, LONG));
      } catch (JournalAlreadyExistsException _) {
        return Optional.empty();
      }
    }
  }

  private static long rows(String key) {
    return session
        .execute("SELECT count(*) FROM storage WHERE key = ? AND n > 0", key)
        .one()
        .getLong(0);
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class What_is_stored {

    /** Cassandra gives up on a read that passes more than 100,000 of them. */
    @Test
    void a_long_journal_can_be_read_from_the_start() {
      other.create(key, LONG);
      long start = (System.currentTimeMillis() - 600_000) * 1_000_000;
      session.execute(
          "UPDATE storage SET start = ?, last = ? WHERE key = ? AND n = 0 IF kind = 'LIVE'",
          start,
          start + 120_000,
          key);
      JournalRef journal = new JournalRef(key, Long.toString(start));
      storeExpired(start, 120_000);
      List<String> live =
          IntStream.range(0, 3)
              .mapToObj(_ -> spi.append(journal, new byte[] {1}, Duration.ofMinutes(2)))
              .toList();

      assertThat(ids(journal)).isEqualTo(live);
      assertThat(other.readLast(journal, 10)).extracting(RawJournalEntry::id).isEqualTo(live);
    }

    private void storeExpired(long start, int count) {
      PreparedStatement insert =
          session.prepare(
              "INSERT INTO storage (key, n, time, expires, data) VALUES (?, ?, 1, 1, 0x01)"
                  + " USING TTL 1");
      List<CompletionStage<?>> sent = new ArrayList<>();
      for (long id = start + 1; id <= start + count; id++) {
        sent.add(session.executeAsync(insert.bind(key, id)));
        if (sent.size() == 250) {
          sent.forEach(each -> each.toCompletableFuture().join());
          sent.clear();
        }
      }
      await()
          .until(
              () ->
                  session
                      .execute("SELECT n FROM storage WHERE key = ? AND n = ?", key, start + count)
                      .all(),
              List::isEmpty);
      assertThatExceptionOfType(ReadFailureException.class).isThrownBy(() -> rows(key));
    }

    @Test
    void a_name_used_again_shows_nothing_of_the_old_journal() {
      JournalRef old = spi.create(key, SHORT);
      append(spi, old);
      await().until(() -> spi.find(key).isEmpty());

      JournalRef journal = spi.create(key, LONG);

      assertThat(rows(key)).isEqualTo(1);
      assertThat(spi.readAfter(journal, START)).isEmpty();
      assertThat(spi.readLast(journal, 10)).isEmpty();
    }

    @Test
    void a_deleted_journal_leaves_no_entries() {
      JournalRef journal = spi.create(key, LONG);
      append(spi, journal);
      append(spi, journal);

      spi.delete(journal);

      assertThat(rows(key)).isZero();
    }

    @Test
    void ttls_that_cassandra_refuses_work() {
      Duration tooLong = Duration.ofDays(30 * 365);
      JournalRef journal = spi.create(key, tooLong);
      String id = spi.append(journal, new byte[] {1}, tooLong);
      String endless = spi.append(journal, new byte[] {1}, Duration.ofSeconds(Long.MAX_VALUE));
      spi.complete(journal, tooLong);

      assertThat(ids(journal)).containsExactly(id, endless);
      assertThat(spi.isComplete(journal)).isTrue();
    }

    @Test
    void cassandra_forgets_what_has_ended() {
      JournalRef journal = spi.create(key, LONG);
      spi.append(journal, new byte[] {1}, Duration.ofMinutes(10));

      assertThat(ttls(key))
          .satisfiesExactly(
              state -> assertThat(state).isBetween(7_100, 7_201),
              entry -> assertThat(entry).isBetween(600, 661));
    }

    private List<Integer> ttls(String key) {
      return session.execute("SELECT ttl(mark) FROM storage WHERE key = ?", key).all().stream()
          .map(row -> row.getInt(0))
          .toList();
    }

    @Test
    void a_page_ends_after_a_megabyte() {
      JournalRef journal = spi.create(key, LONG);
      byte[] large = new byte[800_000];
      List<String> written =
          IntStream.range(0, 3).mapToObj(_ -> spi.append(journal, large, LONG)).toList();

      assertThat(spi.readAfter(journal, START)).hasSize(2);
      assertThat(readAll(journal))
          .hasSize(3)
          .allSatisfy(entry -> assertThat(entry.data()).hasSize(800_000))
          .extracting(RawJournalEntry::id)
          .isEqualTo(written);
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class What_is_asked_of_Cassandra {

    private JournalRef useEverything(CassandraJournalSpi spi) {
      JournalRef journal = spi.create(key, LONG);
      spi.append(journal, new byte[] {1}, Duration.ZERO);
      spi.find(key);
      spi.readAfter(journal, START);
      spi.readLast(journal, 1);
      spi.complete(journal, LONG);
      spi.isComplete(journal);
      spi.delete(journal);
      return journal;
    }

    @Test
    void everything_uses_a_quorum() {
      useEverything(spi);

      assertThat(tampering.statements())
          .hasSizeGreaterThan(8)
          .allSatisfy(statement ->
              assertThat(statement.getConsistencyLevel()).isEqualTo(ConsistencyLevel.QUORUM));
      assertThat(tampering.statements())
          .filteredOn(BatchStatement.class::isInstance)
          .hasSize(4)
          .allSatisfy(change ->
              assertThat(change.getSerialConsistencyLevel()).isEqualTo(ConsistencyLevel.SERIAL));
    }

    /** The driver can repeat a read or a removal on another node. Only we can repeat a change. */
    @Test
    void the_driver_repeats_everything_but_changes() {
      useEverything(spi);

      assertThat(tampering.statements())
          .filteredOn(BatchStatement.class::isInstance)
          .hasSize(4)
          .allSatisfy(change -> assertThat(change.isIdempotent()).isFalse());
      assertThat(tampering.statements())
          .filteredOn(statement -> !(statement instanceof BatchStatement))
          .hasSizeGreaterThan(4)
          .allSatisfy(other -> assertThat(other.isIdempotent()).isTrue());
    }

    @Test
    void one_data_center_is_enough_if_the_driver_says_so() {
      try (CqlSession local = CassandraTestContainer.session("LOCAL_SERIAL")) {
        Tampering watched = new Tampering(local);

        useEverything(new CassandraJournalSpi(watched.session(), "", "storage", false));

        assertThat(watched.statements())
            .hasSizeGreaterThan(8)
            .allSatisfy(statement ->
                assertThat(statement.getConsistencyLevel())
                    .isEqualTo(ConsistencyLevel.LOCAL_QUORUM));
        assertThat(watched.statements())
            .filteredOn(BatchStatement.class::isInstance)
            .hasSize(4)
            .allSatisfy(change ->
                assertThat(change.getSerialConsistencyLevel())
                    .isEqualTo(ConsistencyLevel.LOCAL_SERIAL));
      }
    }

    @Test
    void an_idle_read_is_one_query() {
      JournalRef journal = spi.create(key, LONG);
      String id = append(spi, journal);
      tampering.statements().clear();

      assertThat(spi.readAfter(journal, id)).isEmpty();

      assertThat(tampering.statements()).hasSize(1);
    }

    @Test
    void an_append_is_one_batch() {
      JournalRef journal = spi.create(key, LONG);
      tampering.statements().clear();

      append(spi, journal);

      assertThat(tampering.statements()).singleElement().isInstanceOf(BatchStatement.class);
    }

    @Test
    void failures_are_told() {
      JournalRef journal = spi.create(key, LONG);
      tampering.always(
          _ -> true,
          (_, _) -> {
            throw new NoNodeAvailableException();
          });

      assertThat(
              List.<ThrowingCallable>of(
                  () -> spi.create(key, LONG),
                  () -> spi.find(key),
                  () -> append(spi, journal),
                  () -> spi.readAfter(journal, START),
                  () -> spi.readLast(journal, 1),
                  () -> spi.complete(journal, LONG),
                  () -> spi.isComplete(journal),
                  () -> spi.delete(journal)))
          .hasSize(8)
          .allSatisfy(
              operation -> assertThatExceptionOfType(DriverException.class).isThrownBy(operation));
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Tables {

    @Test
    void that_are_missing_are_told() {
      assertThatIllegalStateException()
          .isThrownBy(() -> new CassandraJournalSpi(session, "", "missing", false))
          .withMessageContaining("missing_cleanup");
    }

    @Test
    void of_an_earlier_version_are_told() {
      assertThatIllegalStateException()
          .isThrownBy(() -> new CassandraJournalSpi(session, "", "substrate_journal", true))
          .withMessageContaining("another layout");
    }

    @Test
    void that_exist_are_used() {
      new CassandraJournalSpi(session, "", "twice", true).create(key, LONG);

      assertThat(new CassandraJournalSpi(session, "", "twice", true).find(key)).isPresent();
    }
  }
}
