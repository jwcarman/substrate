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
package org.jwcarman.substrate.redis.journal;

import io.lettuce.core.RedisClient;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.jwcarman.substrate.contract.JournalSpiContract;
import org.jwcarman.substrate.core.journal.JournalSpi;
import org.jwcarman.substrate.redis.RedisTestContainer;

class RedisJournalSpiContractIT extends JournalSpiContract {

  private static RedisClient client;
  private static RedisJournalSpi spi;

  @BeforeAll
  static void connect() {
    client = RedisTestContainer.client();
    spi = new RedisJournalSpi(client.connect().sync(), "contract:", 100_000);
  }

  @AfterAll
  static void disconnect() {
    client.shutdown();
  }

  @Override
  protected JournalSpi spi() {
    return spi;
  }
}
