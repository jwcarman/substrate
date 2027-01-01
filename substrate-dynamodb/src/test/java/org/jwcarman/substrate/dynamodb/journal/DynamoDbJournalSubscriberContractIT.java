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
package org.jwcarman.substrate.dynamodb.journal;

import org.junit.jupiter.api.BeforeAll;
import org.jwcarman.substrate.contract.JournalSubscriberContract;
import org.jwcarman.substrate.core.journal.JournalSpi;
import org.jwcarman.substrate.core.memory.notifier.InMemoryNotifier;
import org.jwcarman.substrate.core.notifier.NotifierSpi;
import org.jwcarman.substrate.dynamodb.DynamoDbTestContainer;

/** DynamoDB has no notifier of its own, so the two nodes of the suite share one in memory. */
class DynamoDbJournalSubscriberContractIT extends JournalSubscriberContract {

  private static final NotifierSpi NOTIFIER = new InMemoryNotifier();

  private static DynamoDbJournalSpi spi;

  @BeforeAll
  static void create() {
    spi = new DynamoDbJournalSpi(DynamoDbTestContainer.client(), "subscriber:", "subscriber");
    spi.createTable();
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
