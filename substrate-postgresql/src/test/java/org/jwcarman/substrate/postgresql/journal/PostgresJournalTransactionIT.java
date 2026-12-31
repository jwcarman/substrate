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
package org.jwcarman.substrate.postgresql.journal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.postgresql.PostgresTestContainer;
import org.jwcarman.substrate.postgresql.PostgresTestSchema;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** What the journal does to transactions, and what transactions do to the journal. */
@DisplayNameGeneration(DisplayNameGenerator.ReplaceUnderscores.class)
class PostgresJournalTransactionIT {

  private static final Duration LONG = Duration.ofHours(1);

  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
  private HikariDataSource dataSource;
  private JdbcTemplate jdbcTemplate;
  private PostgresJournalSpi journals;

  @BeforeEach
  void setUp() {
    dataSource = PostgresTestContainer.pool();
    PostgresTestSchema.create(dataSource);
    jdbcTemplate = new JdbcTemplate(dataSource);
    jdbcTemplate.update("DELETE FROM substrate_journal_entries");
    jdbcTemplate.update("DELETE FROM substrate_journal");
    journals = new PostgresJournalSpi(jdbcTemplate, "tx:", 100_000);
  }

  @AfterEach
  void tearDown() {
    executor.shutdownNow();
    dataSource.close();
  }

  @Nested
  class In_a_transaction_of_the_caller {

    @Test
    void a_rolled_back_caller_does_not_take_its_entry_along() {
      JournalRef journal = journals.create("tx:rollback", LONG);

      String id =
          inTransaction()
              .execute(status -> {
                status.setRollbackOnly();
                return append(journal, "kept");
              });

      assertThat(journals.readLast(journal, 10))
          .singleElement()
          .satisfies(entry -> assertThat(entry.id()).isEqualTo(id));
    }

    @Test
    void create_and_append_work_in_one_caller_transaction() {
      List<String> seenByOthers =
          inTransaction()
              .execute(_ -> {
                append(journals.create("tx:both", LONG), "first");
                return CompletableFuture.supplyAsync(() -> contentsOf("tx:both"), executor)
                    .orTimeout(5, TimeUnit.SECONDS)
                    .join();
              });

      assertThat(seenByOthers).containsExactly("first");
    }

    @Test
    void a_slow_caller_does_not_block_other_appenders() {
      JournalRef journal = journals.create("tx:slow", LONG);

      inTransaction()
          .executeWithoutResult(_ -> {
            append(journal, "slow");
            assertThat(CompletableFuture.supplyAsync(() -> append(journal, "other"), executor))
                .succeedsWithin(Duration.ofSeconds(1));
          });

      assertThat(contentsOf("tx:slow")).containsExactly("slow", "other");
    }

    @Test
    void the_caller_keeps_its_own_transaction() {
      JournalRef journal = journals.create("tx:own", LONG);

      inTransaction()
          .executeWithoutResult(status -> {
            jdbcTemplate.update(
                "INSERT INTO substrate_atom (key, value, token, expires_at)"
                    + " VALUES ('tx:mine', '', 't', NOW())");
            append(journal, "entry");
            status.setRollbackOnly();
          });

      assertThat(
              jdbcTemplate.queryForObject(
                  "SELECT COUNT(*) FROM substrate_atom WHERE key = 'tx:mine'", Integer.class))
          .isZero();
    }
  }

  @Nested
  class With_a_pool_of_one_connection {

    @BeforeEach
    void shrink() {
      dataSource.getHikariConfigMXBean().setMaximumPoolSize(1);
      dataSource.getHikariConfigMXBean().setMinimumIdle(0);
      dataSource.getHikariConfigMXBean().setConnectionTimeout(1000);
      dataSource.getHikariPoolMXBean().softEvictConnections();
      await().until(() -> dataSource.getHikariPoolMXBean().getTotalConnections() <= 1);
    }

    @Test
    void an_exhausted_pool_fails_in_time() {
      JournalRef journal = journals.create("tx:exhausted", LONG);

      inTransaction()
          .executeWithoutResult(_ -> {
            jdbcTemplate.queryForObject("SELECT 1", Integer.class);
            assertThatThrownBy(() -> append(journal, "too much"))
                .isInstanceOf(DataAccessException.class);
          });

      append(journal, "again");
      assertThat(contentsOf("tx:exhausted")).containsExactly("again");
    }

    @Test
    void a_failed_operation_gives_its_connection_back() {
      JournalRef journal = journals.create("tx:failing", LONG);
      jdbcTemplate.execute("ALTER TABLE substrate_journal_entries RENAME TO elsewhere");
      try {
        assertThatThrownBy(() -> append(journal, "nowhere"))
            .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> journals.delete(journal)).isInstanceOf(DataAccessException.class);
      } finally {
        jdbcTemplate.execute("ALTER TABLE elsewhere RENAME TO substrate_journal_entries");
      }

      append(journal, "here");
      assertThat(contentsOf("tx:failing")).containsExactly("here");
    }
  }

  @Nested
  class When_trimming_fails {

    @Test
    void the_append_that_was_stored_still_succeeds() {
      JournalRef journal = journals.create("tx:trim", LONG);
      jdbcTemplate.execute(
          "CREATE FUNCTION refuse() RETURNS trigger AS"
              + " $$ BEGIN RAISE EXCEPTION 'refused'; END $$ LANGUAGE plpgsql");
      jdbcTemplate.execute(
          "CREATE TRIGGER refuse BEFORE DELETE ON substrate_journal_entries"
              + " EXECUTE FUNCTION refuse()");
      try {
        List<String> ids = IntStream.range(0, 100).mapToObj(i -> append(journal, "" + i)).toList();

        assertThat(ids).hasSize(100).doesNotContainNull();
      } finally {
        jdbcTemplate.execute("DROP FUNCTION refuse() CASCADE");
      }
    }
  }

  @Nested
  class While_a_sweep_is_at_work {

    @Test
    void a_journal_created_during_a_sweep_keeps_its_entries() throws SQLException {
      expired("tx:first", 2);
      expired("tx:second", 1);

      CompletableFuture<Integer> sweep;
      CompletableFuture<String> created;
      try (Connection holder = dataSource.getConnection();
          Statement statement = holder.createStatement()) {
        holder.setAutoCommit(false);
        // The sweep stops here, with both records removed, and the second journal's entries not.
        statement.execute(
            "SELECT id FROM substrate_journal_entries WHERE key = 'tx:first' FOR UPDATE");
        sweep = CompletableFuture.supplyAsync(() -> journals.sweep(10), executor);
        await().until(() -> waitingForLocks() == 1);
        created =
            CompletableFuture.supplyAsync(
                () -> append(journals.create("tx:second", LONG), "new"), executor);
        await().until(() -> created.isDone() || waitingForLocks() == 2);
        holder.rollback();
      }

      assertThat(sweep).succeedsWithin(Duration.ofSeconds(5)).isEqualTo(2);
      assertThat(created).succeedsWithin(Duration.ofSeconds(5));
      assertThat(contentsOf("tx:second")).containsExactly("new");
    }

    private void expired(String key, int minutesAgo) {
      append(journals.create(key, LONG), "old");
      jdbcTemplate.update(
          "UPDATE substrate_journal SET dies_at = NOW() - ? * INTERVAL '1 minute' WHERE key = ?",
          minutesAgo,
          key);
    }

    private int waitingForLocks() {
      return jdbcTemplate.queryForObject(
          "SELECT COUNT(*) FROM pg_stat_activity"
              + " WHERE wait_event_type = 'Lock' AND query LIKE '%substrate_journal%'",
          Integer.class);
    }
  }

  private TransactionTemplate inTransaction() {
    return new TransactionTemplate(new JdbcTransactionManager(dataSource));
  }

  private String append(JournalRef journal, String text) {
    return journals.append(journal, text.getBytes(StandardCharsets.UTF_8), LONG);
  }

  private List<String> contentsOf(String key) {
    return journals.readLast(journals.find(key).orElseThrow(), 100).stream()
        .map(entry -> new String(entry.data(), StandardCharsets.UTF_8))
        .toList();
  }
}
