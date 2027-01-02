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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.SimpleStatement;
import com.datastax.oss.driver.api.core.metadata.Node;
import com.datastax.oss.driver.api.core.servererrors.InvalidQueryException;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

@DisplayNameGeneration(ReplaceUnderscores.class)
class CassandraStatementsTest {

  private static final String CREATE = "CREATE TABLE IF NOT EXISTS mine (key text PRIMARY KEY)";
  private static final String SELECT = "SELECT key FROM mine WHERE key = ?";

  private final CqlSession session = mock(CqlSession.class, RETURNS_DEEP_STUBS);
  private final PreparedStatement prepared = mock(PreparedStatement.class);
  private final InvalidQueryException noTable =
      new InvalidQueryException(mock(Node.class), "table mine does not exist");
  private final InvalidQueryException noColumn =
      new InvalidQueryException(mock(Node.class), "Undefined column name key in table mine");

  private CassandraStatements statements(Duration patience) {
    return new CassandraStatements(session, CassandraConsistency.of(session), patience);
  }

  private void verifyPrepared(int times) {
    verify(session, times(times)).prepare(any(SimpleStatement.class));
  }

  /** Another instance created it on another node, and the one that is asked hasn't heard yet. */
  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class When_a_node_does_not_know_the_new_table_yet {

    @AfterEach
    void clearInterrupt() {
      Thread.interrupted();
    }

    @Test
    void it_is_asked_again() {
      when(session.prepare(any(SimpleStatement.class)))
          .thenThrow(noTable)
          .thenThrow(noTable)
          .thenReturn(prepared);
      CassandraStatements statements = statements(Duration.ofSeconds(10));
      statements.createTable(CREATE);

      assertThat(statements.prepare(SELECT, true)).isSameAs(prepared);
      verifyPrepared(3);
    }

    @Test
    void it_is_not_asked_for_ever() {
      when(session.prepare(any(SimpleStatement.class))).thenThrow(noTable);
      CassandraStatements statements = statements(Duration.ofSeconds(1));
      statements.createTable(CREATE);

      assertThatThrownBy(() -> statements.prepare(SELECT, true)).isSameAs(noTable);
      verify(session, atLeast(2)).prepare(any(SimpleStatement.class));
    }

    @Test
    void an_interrupt_ends_the_wait() {
      when(session.prepare(any(SimpleStatement.class))).thenThrow(noTable);
      CassandraStatements statements = statements(Duration.ofSeconds(10));
      statements.createTable(CREATE);
      Thread.currentThread().interrupt();

      assertThatThrownBy(() -> statements.prepare(SELECT, true)).isSameAs(noTable);
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
      verifyPrepared(1);
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Waiting_would_not_help {

    @Test
    void if_the_table_has_other_columns() {
      when(session.prepare(any(SimpleStatement.class))).thenThrow(noColumn);
      CassandraStatements statements = statements(Duration.ofSeconds(10));
      statements.createTable(CREATE);

      assertThatThrownBy(() -> statements.prepare(SELECT, true)).isSameAs(noColumn);
      verifyPrepared(1);
    }

    @Test
    void if_the_application_should_have_created_the_table() {
      when(session.prepare(any(SimpleStatement.class))).thenThrow(noTable);
      CassandraStatements statements = statements(Duration.ofSeconds(10));

      assertThatThrownBy(() -> statements.prepare(SELECT, true)).isSameAs(noTable);
      verifyPrepared(1);
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Creating_a_table {

    /** While Cassandra is being upgraded, its nodes don't agree, and every start would be slow. */
    @Test
    void does_not_wait_for_all_nodes_to_agree() {
      statements(Duration.ofSeconds(10)).createTable(CREATE);

      verify(session, never()).checkSchemaAgreement();
    }

    @Test
    void may_take_longer_than_other_statements() {
      statements(Duration.ofSeconds(10)).createTable(CREATE);

      verify(session)
          .execute(SimpleStatement.newInstance(CREATE).setTimeout(Duration.ofSeconds(10)));
    }
  }
}
