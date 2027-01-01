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
package org.jwcarman.substrate.hazelcast.journal;

import com.hazelcast.config.Config;
import com.hazelcast.core.Hazelcast;
import com.hazelcast.core.HazelcastInstance;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.jwcarman.substrate.contract.JournalSpiContract;
import org.jwcarman.substrate.core.journal.JournalSpi;

class HazelcastJournalSpiContractIT extends JournalSpiContract {

  private static HazelcastInstance hazelcast;
  private static HazelcastJournalSpi spi;

  @BeforeAll
  static void start() {
    Config config = new Config();
    config.setClusterName("contract-" + System.nanoTime());
    config.getNetworkConfig().getJoin().getAutoDetectionConfig().setEnabled(false);
    hazelcast = Hazelcast.newHazelcastInstance(config);
    JournalMap.configure(hazelcast, "contract");
    spi = new HazelcastJournalSpi(hazelcast, "contract:", "contract", 100_000);
  }

  @AfterAll
  static void stop() {
    hazelcast.shutdown();
  }

  @Override
  protected JournalSpi spi() {
    return spi;
  }
}
