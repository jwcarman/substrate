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

import java.util.Properties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.postgresql.atom.PostgresAtomSpi;
import org.jwcarman.substrate.postgresql.journal.PostgresJournalSpi;
import org.jwcarman.substrate.postgresql.mailbox.PostgresMailboxSpi;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * Sweeps with planner settings that make PostgreSQL run an {@code IN} subquery again for every row
 * it looks at, instead of once. The limit on each batch must hold whatever the plan.
 */
@DisplayNameGeneration(ReplaceUnderscores.class)
class PostgresSweepLimitIT {

  private static final String RERUN_SUBQUERIES =
      "-c enable_hashjoin=off -c enable_mergejoin=off -c enable_hashagg=off"
          + " -c enable_sort=off -c enable_material=off";

  private static final String TEN_EXPIRED =
      " SELECT 'key-' || i, NOW() - INTERVAL '1 minute' FROM generate_series(1, 10) i";

  private JdbcTemplate jdbcTemplate;

  @BeforeEach
  void setUp() {
    DriverManagerDataSource dataSource =
        new DriverManagerDataSource(
            PostgresTestContainer.INSTANCE.getJdbcUrl(),
            PostgresTestContainer.INSTANCE.getUsername(),
            PostgresTestContainer.INSTANCE.getPassword());
    PostgresTestSchema.create(dataSource);
    Properties properties = new Properties();
    properties.setProperty("options", RERUN_SUBQUERIES);
    dataSource.setConnectionProperties(properties);
    jdbcTemplate = new JdbcTemplate(dataSource);
    jdbcTemplate.update("DELETE FROM substrate_atom");
    jdbcTemplate.update("DELETE FROM substrate_mailbox");
    jdbcTemplate.update("DELETE FROM substrate_journal_entries");
    jdbcTemplate.update("DELETE FROM substrate_journal");
  }

  @Test
  void of_atoms_stops_at_the_limit() {
    jdbcTemplate.update(
        "INSERT INTO substrate_atom (key, expires_at, value, token)"
            + " SELECT 'key-' || i, NOW() - INTERVAL '1 minute', '', 't'"
            + " FROM generate_series(1, 10) i");

    assertThat(new PostgresAtomSpi(jdbcTemplate, "atom:").sweep(4)).isEqualTo(4);
    assertThat(rowsIn("substrate_atom")).isEqualTo(6);
  }

  @Test
  void of_mailboxes_stops_at_the_limit() {
    jdbcTemplate.update("INSERT INTO substrate_mailbox (key, expires_at)" + TEN_EXPIRED);

    assertThat(new PostgresMailboxSpi(jdbcTemplate, "mailbox:").sweep(4)).isEqualTo(4);
    assertThat(rowsIn("substrate_mailbox")).isEqualTo(6);
  }

  @Test
  void of_journals_stops_at_the_limit() {
    jdbcTemplate.update(
        "INSERT INTO substrate_journal (key, dies_at, inactivity_ttl_millis, completed)"
            + " SELECT 'key-' || i, NOW() - INTERVAL '1 minute', 0, FALSE"
            + " FROM generate_series(1, 10) i");

    assertThat(new PostgresJournalSpi(jdbcTemplate, "journal:", 100).sweep(4)).isEqualTo(4);
    assertThat(rowsIn("substrate_journal")).isEqualTo(6);
  }

  @Test
  void of_journal_entries_stops_at_the_limit() {
    jdbcTemplate.update(
        "INSERT INTO substrate_journal_entries (key, data, timestamp, expires_at)"
            + " SELECT 'key', '', NOW(), NOW() - INTERVAL '1 minute'"
            + " FROM generate_series(1, 10) i");

    assertThat(new PostgresJournalSpi(jdbcTemplate, "journal:", 100).sweep(4)).isEqualTo(4);
    assertThat(rowsIn("substrate_journal_entries")).isEqualTo(6);
  }

  private int rowsIn(String table) {
    return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
  }
}
