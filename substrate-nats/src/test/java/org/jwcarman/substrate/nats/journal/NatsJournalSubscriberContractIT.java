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
package org.jwcarman.substrate.nats.journal;

import io.nats.client.Connection;
import java.time.Duration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.jwcarman.substrate.contract.JournalSubscriberContract;
import org.jwcarman.substrate.core.journal.JournalSpi;
import org.jwcarman.substrate.core.notifier.NotifierSpi;
import org.jwcarman.substrate.nats.NatsTestContainer;
import org.jwcarman.substrate.nats.notifier.NatsNotifierSpi;

class NatsJournalSubscriberContractIT extends JournalSubscriberContract {

  private static Connection connection;
  private static NatsJournalSpi spi;
  private static NatsNotifierSpi notifier;

  @BeforeAll
  static void connect() throws Exception {
    connection = NatsTestContainer.connect();
    spi =
        new NatsJournalSpi(
            connection,
            "contract-subscribers:",
            "contract-subscribers",
            100_000,
            Duration.ofSeconds(2),
            100);
    notifier = new NatsNotifierSpi(connection, "contract-subscribers");
    notifier.start();
  }

  @AfterAll
  static void disconnect() throws Exception {
    notifier.stop();
    connection.close();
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
