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
import org.jwcarman.substrate.core.autoconfigure.SubstrateAutoConfiguration;
import org.jwcarman.substrate.core.journal.JournalSpi;
import org.jwcarman.substrate.hazelcast.HazelcastAutoConfiguration;
import org.jwcarman.substrate.hazelcast.HazelcastProperties;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.InvalidConfigurationPropertyValueException;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

@AutoConfiguration(
    after = HazelcastAutoConfiguration.class,
    before = SubstrateAutoConfiguration.class)
@ConditionalOnClass(HazelcastInstance.class)
@ConditionalOnProperty(
    prefix = "substrate.hazelcast.journal",
    name = "enabled",
    havingValue = "true",
    matchIfMissing = true)
public class HazelcastJournalAutoConfiguration {

  private static final String PREFIX = "substrate.hazelcast.journal.";

  HazelcastJournalAutoConfiguration(Environment environment) {
    reject(
        environment,
        "ringbuffer-ttl",
        "Journals on Hazelcast keep the TTLs that the application gives them, instead of one age"
            + " for all. Remove the property.");
    reject(
        environment,
        "ringbuffer-capacity",
        "Journals on Hazelcast are no longer ring buffers. Use " + PREFIX + "max-entries instead.");
  }

  /** Without this, somebody who relied on a property would not notice that it does nothing. */
  private static void reject(Environment environment, String name, String reason) {
    Binder.get(environment)
        .bind(PREFIX + name, String.class)
        .ifBound(value -> {
          throw new InvalidConfigurationPropertyValueException(PREFIX + name, value, reason);
        });
  }

  @Bean
  @ConditionalOnMissingBean(JournalSpi.class)
  public HazelcastJournalSpi hazelcastJournal(
      HazelcastInstance hazelcastInstance, HazelcastProperties properties) {
    HazelcastProperties.JournalProperties journal = properties.journal();
    JournalMap.configure(hazelcastInstance, journal.mapName());
    return new HazelcastJournalSpi(
        hazelcastInstance, journal.prefix(), journal.mapName(), journal.maxEntries());
  }
}
