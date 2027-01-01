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
import org.jwcarman.substrate.cassandra.CassandraAutoConfiguration;
import org.jwcarman.substrate.cassandra.CassandraProperties;
import org.jwcarman.substrate.core.autoconfigure.SubstrateAutoConfiguration;
import org.jwcarman.substrate.core.journal.JournalSpi;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.InvalidConfigurationPropertyValueException;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;

@AutoConfiguration(
    after = CassandraAutoConfiguration.class,
    before = SubstrateAutoConfiguration.class)
@ConditionalOnClass(CqlSession.class)
@ConditionalOnProperty(
    prefix = "substrate.cassandra.journal",
    name = "enabled",
    havingValue = "true",
    matchIfMissing = true)
public class CassandraJournalAutoConfiguration {

  private static final String DEFAULT_TTL = "substrate.cassandra.journal.default-ttl";

  /** Without this, somebody who relied on the property would not notice that it is gone. */
  CassandraJournalAutoConfiguration(Environment environment) {
    Binder.get(environment)
        .bind(DEFAULT_TTL, String.class)
        .ifBound(value -> {
          throw new InvalidConfigurationPropertyValueException(
              DEFAULT_TTL,
              value,
              "Journals on Cassandra keep the TTLs that the application gives them."
                  + " Remove the property.");
        });
  }

  @Bean
  @ConditionalOnMissingBean(JournalSpi.class)
  public CassandraJournalSpi cassandraJournal(
      CqlSession cqlSession, CassandraProperties properties) {
    return new CassandraJournalSpi(
        cqlSession,
        properties.journal().prefix(),
        properties.journal().tableName(),
        properties.journal().autoCreateSchema());
  }
}
