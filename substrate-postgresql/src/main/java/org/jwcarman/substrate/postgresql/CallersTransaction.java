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

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.springframework.jdbc.core.ArgumentPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCallback;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.RowMapperResultSetExtractor;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Runs statements that write in the caller's transaction, or commits them at once if there is none.
 * {@link JdbcTemplate} alone leaves that to the connection: from a pool with auto-commit turned
 * off, the pool would roll back what was written, and nobody would find out.
 */
public final class CallersTransaction {

  private final JdbcTemplate jdbcTemplate;

  /**
   * Runs the statements with a template.
   *
   * @param jdbcTemplate the template
   */
  public CallersTransaction(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  /**
   * Runs a statement that changes rows.
   *
   * @param sql the statement
   * @param arguments its parameters
   * @return how many rows it changed
   */
  public int update(String sql, Object... arguments) {
    Integer changed = run(sql, PreparedStatement::executeUpdate, arguments);
    return changed == null ? 0 : changed;
  }

  /**
   * Runs a statement that writes and returns rows.
   *
   * @param <T> the type of a row
   * @param sql the statement
   * @param mapper reads one row
   * @param arguments the statement's parameters
   * @return the rows
   */
  public <T> List<T> query(String sql, RowMapper<T> mapper, Object... arguments) {
    return run(
        sql,
        statement -> {
          try (ResultSet rows = statement.executeQuery()) {
            return new RowMapperResultSetExtractor<>(mapper).extractData(rows);
          }
        },
        arguments);
  }

  private <T> T run(String sql, PreparedStatementCallback<T> work, Object... arguments) {
    return jdbcTemplate.execute(
        sql,
        (PreparedStatementCallback<T>)
            statement -> {
              new ArgumentPreparedStatementSetter(arguments).setValues(statement);
              T result = work.doInPreparedStatement(statement);
              commitIfAlone(statement.getConnection());
              return result;
            });
  }

  private static void commitIfAlone(Connection connection) throws SQLException {
    if (!TransactionSynchronizationManager.isActualTransactionActive()
        && !connection.getAutoCommit()) {
      connection.commit();
    }
  }
}
