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

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.jwcarman.substrate.contract.JournalSubscriberContract;
import org.jwcarman.substrate.core.journal.JournalSpi;
import org.jwcarman.substrate.core.memory.notifier.InMemoryNotifier;
import org.jwcarman.substrate.core.notifier.NotifierSpi;
import org.jwcarman.substrate.postgresql.PostgresTestContainer;
import org.jwcarman.substrate.postgresql.PostgresTestSchema;
import org.springframework.jdbc.core.JdbcTemplate;

class PostgresJournalSubscriberContractIT extends JournalSubscriberContract {

  private static HikariDataSource dataSource;
  private static PostgresJournalSpi spi;

  private final InMemoryNotifier notifier = new InMemoryNotifier();

  @BeforeAll
  static void connect() {
    dataSource = PostgresTestContainer.pool();
    PostgresTestSchema.create(dataSource);
    spi = new PostgresJournalSpi(new JdbcTemplate(dataSource), "contract-subscribers:", 100_000);
  }

  @AfterAll
  static void disconnect() {
    dataSource.close();
  }

  @Override
  protected JournalSpi spi() {
    return spi;
  }

  @Override
  protected NotifierSpi notifier() {
    return notifier;
  }
}
