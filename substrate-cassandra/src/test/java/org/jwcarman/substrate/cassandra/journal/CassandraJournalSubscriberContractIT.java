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

import com.datastax.oss.driver.api.core.CqlSession;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.jwcarman.substrate.cassandra.CassandraTestContainer;
import org.jwcarman.substrate.contract.JournalSubscriberContract;
import org.jwcarman.substrate.core.journal.JournalSpi;
import org.jwcarman.substrate.core.memory.notifier.InMemoryNotifier;
import org.jwcarman.substrate.core.notifier.NotifierSpi;

/** Cassandra has no notifier of its own, so the two nodes of the suite share one in memory. */
class CassandraJournalSubscriberContractIT extends JournalSubscriberContract {

  private static final NotifierSpi NOTIFIER = new InMemoryNotifier();

  private static CqlSession session;
  private static JournalSpi spi;

  @BeforeAll
  static void open() {
    session = CassandraTestContainer.session();
    spi = new CassandraJournalSpi(session, "subscriber:", "subscriber", true);
  }

  @AfterAll
  static void close() {
    session.close();
  }

  @Override
  protected JournalSpi spi() {
    return spi;
  }

  @Override
  protected NotifierSpi notifier() {
    return NOTIFIER;
  }
}
