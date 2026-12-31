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
import io.lettuce.core.codec.ByteArrayCodec;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.jwcarman.substrate.contract.JournalSubscriberContract;
import org.jwcarman.substrate.core.journal.JournalSpi;
import org.jwcarman.substrate.core.notifier.NotifierSpi;
import org.jwcarman.substrate.redis.RedisTestContainer;
import org.jwcarman.substrate.redis.notifier.RedisNotifierSpi;

class RedisJournalSubscriberContractIT extends JournalSubscriberContract {

  private static RedisClient client;
  private static RedisJournalSpi spi;
  private static RedisNotifierSpi notifier;

  @BeforeAll
  static void connect() {
    client = RedisTestContainer.client();
    spi = new RedisJournalSpi(client.connect().sync(), "contract-subscribers:", 100_000);
    notifier =
        new RedisNotifierSpi(
            client.connectPubSub(ByteArrayCodec.INSTANCE),
            client.connect(ByteArrayCodec.INSTANCE).sync(),
            "contract-subscribers".getBytes(StandardCharsets.UTF_8));
    notifier.start();
  }

  @AfterAll
  static void disconnect() {
    notifier.stop();
    client.shutdown();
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
