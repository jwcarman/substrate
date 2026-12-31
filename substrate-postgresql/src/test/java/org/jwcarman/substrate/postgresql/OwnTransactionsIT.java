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
package org.jwcarman.substrate.postgresql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * What {@link OwnTransactions} leaves on a connection that nobody tidies up. HikariCP rolls back
 * and resets what is returned to it, which would hide a missing commit or rollback from these
 * tests.
 */
@DisplayNameGeneration(ReplaceUnderscores.class)
class OwnTransactionsIT {

  private static final String INSERT = "INSERT INTO own_transactions (number) VALUES (?)";

  private HikariDataSource pool;
  private JdbcTemplate others;
  private Connection connection;
  private JdbcTemplate jdbcTemplate;
  private OwnTransactions transactions;

  @BeforeEach
  void setUp() throws SQLException {
    pool = PostgresTestContainer.pool();
    others = new JdbcTemplate(pool);
    others.execute("CREATE TABLE own_transactions (number INT PRIMARY KEY)");
    connection =
        DriverManager.getConnection(pool.getJdbcUrl(), pool.getUsername(), pool.getPassword());
    jdbcTemplate = new JdbcTemplate(new SingleConnectionDataSource(connection, true));
    transactions = new OwnTransactions(jdbcTemplate);
  }

  @AfterEach
  void tearDown() throws SQLException {
    // First, since an open transaction of its would hold up the DROP.
    connection.close();
    others.execute("DROP TABLE own_transactions");
    pool.close();
  }

  @ParameterizedTest(name = "auto-commit {0}")
  @ValueSource(booleans = {true, false})
  void a_statement_that_changes_rows_is_committed(boolean automatic) throws SQLException {
    connection.setAutoCommit(automatic);

    int changed = transactions.update(INSERT, 1);

    assertThat(changed).isEqualTo(1);
    assertThat(seenByOthers()).containsExactly(1);
  }

  @ParameterizedTest(name = "auto-commit {0}")
  @ValueSource(booleans = {true, false})
  void a_statement_that_returns_rows_is_committed(boolean automatic) throws SQLException {
    connection.setAutoCommit(automatic);

    var rows = transactions.query(INSERT + " RETURNING number", (row, _) -> row.getInt(1), 1);

    assertThat(rows).containsExactly(1);
    assertThat(seenByOthers()).containsExactly(1);
  }

  @ParameterizedTest(name = "auto-commit {0}")
  @ValueSource(booleans = {true, false})
  void several_statements_are_committed_and_the_connection_is_left_as_it_was(boolean automatic)
      throws SQLException {
    connection.setAutoCommit(automatic);

    List<Integer> returned =
        transactions.inTransaction(statements -> {
          int changed = statements.update(INSERT, 1);
          return statements.query(
              INSERT + " RETURNING number", (row, _) -> row.getInt(1) + changed, 2);
        });

    assertThat(returned).containsExactly(3);
    assertThat(seenByOthers()).containsExactly(1, 2);
    assertThat(connection.getAutoCommit()).isEqualTo(automatic);
  }

  @ParameterizedTest(name = "auto-commit {0}")
  @ValueSource(booleans = {true, false})
  void work_that_fails_is_undone_and_the_connection_is_left_as_it_was(boolean automatic)
      throws SQLException {
    connection.setAutoCommit(automatic);
    var failure = new IllegalStateException("after the first statement");

    assertThatThrownBy(() -> insertAndFail(failure)).isSameAs(failure).hasNoSuppressedExceptions();

    assertThat(connection.getAutoCommit()).isEqualTo(automatic);
    // Would commit what is left of the failed work.
    transactions.update(INSERT, 2);
    assertThat(seenByOthers()).containsExactly(2);
  }

  @ParameterizedTest(name = "auto-commit {0}")
  @ValueSource(booleans = {true, false})
  void a_statement_that_fails_leaves_the_connection_usable(boolean automatic) throws SQLException {
    connection.setAutoCommit(automatic);
    transactions.update(INSERT, 1);

    var failure = catchThrowable(() -> transactions.update(INSERT, 1));

    assertThat(failure).isInstanceOf(DuplicateKeyException.class);
    assertThat(failure.getCause()).hasNoSuppressedExceptions();
    transactions.update(INSERT, 2);
    assertThat(seenByOthers()).containsExactly(1, 2);
  }

  @Test
  void a_failed_rollback_does_not_hide_what_went_wrong() {
    var failure = new IllegalStateException("the first failure");

    var thrown =
        catchThrowable(() -> transactions.inTransaction(_ -> closeConnectionAndFail(failure)));

    assertThat(thrown).isSameAs(failure);
    assertThat(thrown.getSuppressed())
        .singleElement()
        .satisfies(suppressed -> assertThat(suppressed).isInstanceOf(SQLException.class));
  }

  @Test
  void a_failure_that_the_translator_does_not_know_is_still_a_data_access_exception() {
    jdbcTemplate.setExceptionTranslator((_, _, _) -> null);
    transactions.update(INSERT, 1);

    assertThatThrownBy(() -> transactions.update(INSERT, 1))
        .isInstanceOf(UncategorizedSQLException.class);
  }

  @Test
  void a_transaction_aware_proxy_does_not_lead_to_the_callers_transaction() {
    var proxied = new OwnTransactions(new JdbcTemplate(new TransactionAwareDataSourceProxy(pool)));

    new TransactionTemplate(new JdbcTransactionManager(pool))
        .executeWithoutResult(status -> {
          others.update(INSERT, 2);
          proxied.update(INSERT, 1);
          status.setRollbackOnly();
        });

    assertThat(seenByOthers()).containsExactly(1);
  }

  private void insertAndFail(RuntimeException failure) {
    transactions.inTransaction(statements -> {
      statements.update(INSERT, 1);
      throw failure;
    });
  }

  private Object closeConnectionAndFail(RuntimeException failure) throws SQLException {
    connection.close();
    throw failure;
  }

  private List<Integer> seenByOthers() {
    return others.queryForList(
        "SELECT number FROM own_transactions ORDER BY number", Integer.class);
  }
}
