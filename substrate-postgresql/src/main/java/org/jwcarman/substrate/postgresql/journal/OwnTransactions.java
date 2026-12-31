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

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.UncategorizedSQLException;
import org.springframework.jdbc.core.ArgumentPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.RowMapperResultSetExtractor;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.jdbc.support.JdbcUtils;

/**
 * Runs statements in transactions of their own, on connections of their own, whatever transaction
 * the calling thread is in. {@link JdbcTemplate} would join the caller's: what it wrote could still
 * be rolled back after its ID was returned, and its locks would hold up others until the caller is
 * done.
 */
final class OwnTransactions {

  /** What happens in one transaction. */
  interface Work<T> {
    T run(Statements statements) throws SQLException;
  }

  private static final String TASK = "Substrate journal";

  private final JdbcTemplate jdbcTemplate;

  OwnTransactions(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  /** Runs one statement, which is a transaction, and returns its rows. */
  <T> List<T> query(String sql, RowMapper<T> mapper, Object... arguments) {
    return onConnection(connection -> {
      List<T> rows = new Statements(connection).query(sql, mapper, arguments);
      commitUnlessAutomatic(connection);
      return rows;
    });
  }

  /** Runs one statement, which is a transaction, and returns how many rows it changed. */
  int update(String sql, Object... arguments) {
    return onConnection(connection -> {
      int changed = new Statements(connection).update(sql, arguments);
      commitUnlessAutomatic(connection);
      return changed;
    });
  }

  /** Runs several statements in one transaction. */
  <T> T inTransaction(Work<T> work) {
    return onConnection(connection -> {
      boolean automatic = connection.getAutoCommit();
      connection.setAutoCommit(false);
      T result = work.run(new Statements(connection));
      connection.commit();
      connection.setAutoCommit(automatic);
      return result;
    });
  }

  private static void commitUnlessAutomatic(Connection connection) throws SQLException {
    if (!connection.getAutoCommit()) {
      connection.commit();
    }
  }

  private interface OnConnection<T> {
    T run(Connection connection) throws SQLException;
  }

  private <T> T onConnection(OnConnection<T> work) {
    try (Connection connection = dataSource().getConnection()) {
      boolean automatic = connection.getAutoCommit();
      try {
        return work.run(connection);
      } catch (SQLException | RuntimeException e) {
        undo(connection, automatic, e);
        throw e;
      }
    } catch (SQLException e) {
      throw translated(e);
    }
  }

  private static void undo(Connection connection, boolean automatic, Exception cause) {
    try {
      if (!connection.getAutoCommit()) {
        connection.rollback();
        connection.setAutoCommit(automatic);
      }
    } catch (SQLException e) {
      cause.addSuppressed(e);
    }
  }

  private RuntimeException translated(SQLException e) {
    DataAccessException translated = jdbcTemplate.getExceptionTranslator().translate(TASK, null, e);
    return translated == null ? new UncategorizedSQLException(TASK, null, e) : translated;
  }

  /** The proxy would hand out the caller's connection. */
  private DataSource dataSource() {
    DataSource configured = Objects.requireNonNull(jdbcTemplate.getDataSource(), "dataSource");
    return configured instanceof TransactionAwareDataSourceProxy proxy
        ? Objects.requireNonNull(proxy.getTargetDataSource(), "targetDataSource")
        : configured;
  }

  /** Statements on one connection. */
  record Statements(Connection connection) {

    <T> List<T> query(String sql, RowMapper<T> mapper, Object... arguments) throws SQLException {
      try (PreparedStatement statement = prepare(sql, arguments);
          ResultSet rows = statement.executeQuery()) {
        return new RowMapperResultSetExtractor<>(mapper).extractData(rows);
      }
    }

    int update(String sql, Object... arguments) throws SQLException {
      try (PreparedStatement statement = prepare(sql, arguments)) {
        return statement.executeUpdate();
      }
    }

    private PreparedStatement prepare(String sql, Object... arguments) throws SQLException {
      PreparedStatement statement = connection.prepareStatement(sql);
      try {
        new ArgumentPreparedStatementSetter(arguments).setValues(statement);
        return statement;
      } catch (SQLException | RuntimeException e) {
        JdbcUtils.closeStatement(statement);
        throw e;
      }
    }
  }
}
