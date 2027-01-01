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
package org.jwcarman.substrate.cassandra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

import com.datastax.oss.driver.api.core.CqlSession;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.cassandra.atom.CassandraAtomAutoConfiguration;
import org.jwcarman.substrate.cassandra.atom.CassandraAtomSpi;
import org.jwcarman.substrate.cassandra.journal.CassandraJournalAutoConfiguration;
import org.jwcarman.substrate.cassandra.journal.CassandraJournalSpi;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

class CassandraDisablePropertyTest {

  private final ApplicationContextRunner contextRunner =
      new ApplicationContextRunner()
          .withConfiguration(
              AutoConfigurations.of(
                  CassandraAutoConfiguration.class,
                  CassandraJournalAutoConfiguration.class,
                  CassandraAtomAutoConfiguration.class))
          .withUserConfiguration(MockCqlSessionConfiguration.class);

  @Test
  void disablingJournalPreventsJournalBean() {
    contextRunner
        .withPropertyValues("substrate.cassandra.journal.enabled=false")
        .run(context -> assertThat(context).doesNotHaveBean(CassandraJournalSpi.class));
  }

  @Test
  void disablingAtomPreventsAtomBean() {
    contextRunner
        .withPropertyValues("substrate.cassandra.atom.enabled=false")
        .run(context -> assertThat(context).doesNotHaveBean(CassandraAtomSpi.class));
  }

  @Configuration(proxyBeanMethods = false)
  static class MockCqlSessionConfiguration {

    @Bean
    CqlSession cqlSession() {
      CqlSession session = mock(CqlSession.class, RETURNS_DEEP_STUBS);
      return session;
    }
  }
}
