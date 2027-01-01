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

import com.hazelcast.core.HazelcastInstance;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.jwcarman.substrate.contract.JournalSubscriberContract;
import org.jwcarman.substrate.core.journal.JournalSpi;
import org.jwcarman.substrate.core.notifier.NotifierSpi;
import org.jwcarman.substrate.hazelcast.TestCluster;
import org.jwcarman.substrate.hazelcast.notifier.HazelcastNotifierSpi;

class HazelcastJournalSubscriberContractIT extends JournalSubscriberContract {

  private static final TestCluster CLUSTER = new TestCluster();
  private static HazelcastJournalSpi spi;
  private static HazelcastNotifierSpi notifier;

  @BeforeAll
  static void start() {
    HazelcastInstance hazelcast = CLUSTER.member();
    JournalMap.configure(hazelcast, "journals");
    spi = new HazelcastJournalSpi(hazelcast, "contract:", "journals", 100_000);
    notifier = new HazelcastNotifierSpi(hazelcast, "notices");
    notifier.start();
  }

  @AfterAll
  static void stop() {
    notifier.stop();
    CLUSTER.close();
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
