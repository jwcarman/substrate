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
package org.jwcarman.substrate.cassandra;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.SimpleStatement;
import com.datastax.oss.driver.api.core.servererrors.InvalidQueryException;
import java.time.Duration;

/**
 * Creates tables and prepares statements, when several instances of an application may be starting
 * at once.
 *
 * <p>If another instance has just created a table, some of Cassandra's nodes don't know it yet, and
 * the driver doesn't wait for them as it does for a table that it created itself. So this asks
 * again if a node doesn't know the table. It doesn't wait for all nodes to agree on the schema,
 * because they never do while Cassandra is being upgraded.
 */
public final class CassandraStatements {

  private static final Duration PATIENCE = Duration.ofSeconds(10);
  private static final Duration PAUSE = Duration.ofMillis(100);

  private final CqlSession session;
  private final CassandraConsistency consistency;
  private final Duration patience;
  private boolean created;

  /**
   * Makes statements for a session.
   *
   * @param session the session to use
   * @param consistency the consistency levels of the statements
   */
  public CassandraStatements(CqlSession session, CassandraConsistency consistency) {
    this(session, consistency, PATIENCE);
  }

  CassandraStatements(CqlSession session, CassandraConsistency consistency, Duration patience) {
    this.session = session;
    this.consistency = consistency;
    this.patience = patience;
  }

  /**
   * Creates a table if it doesn't exist. Statements prepared after this wait for it.
   *
   * @param cql a {@code CREATE TABLE IF NOT EXISTS} statement
   */
  public void createTable(String cql) {
    session.execute(SimpleStatement.newInstance(cql).setTimeout(PATIENCE));
    created = true;
  }

  /**
   * Prepares a statement.
   *
   * @param cql the statement's text
   * @param idempotent whether the driver may repeat the statement on another node when one fails
   * @return the prepared statement
   */
  public PreparedStatement prepare(String cql, boolean idempotent) {
    SimpleStatement statement = consistency.statement(cql).setIdempotent(idempotent);
    long start = System.nanoTime();
    while (true) {
      try {
        return session.prepare(statement);
      } catch (InvalidQueryException e) {
        boolean late = System.nanoTime() - start >= patience.toNanos();
        if (!created || isAboutColumns(e) || late || !pause()) {
          throw e;
        }
      }
    }
  }

  /**
   * If Cassandra ever words this differently, a table with other columns is only reported later.
   */
  private static boolean isAboutColumns(InvalidQueryException e) {
    return String.valueOf(e.getMessage()).startsWith("Undefined column");
  }

  /** Returns false if the thread was interrupted. */
  private static boolean pause() {
    try {
      Thread.sleep(PAUSE);
      return true;
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
      return false;
    }
  }
}
