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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.SimpleStatement;
import java.util.List;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.cassandra.CassandraAutoConfiguration;
import org.jwcarman.substrate.core.autoconfigure.SubstrateAutoConfiguration;
import org.jwcarman.substrate.core.journal.JournalSpi;
import org.jwcarman.substrate.core.memory.journal.InMemoryJournalSpi;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

class CassandraJournalAutoConfigurationTest {

  @Test
  void createsCassandraJournalSpiBean() {
    new ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(
                CassandraAutoConfiguration.class, CassandraJournalAutoConfiguration.class))
        .withUserConfiguration(MockCqlSessionConfiguration.class)
        .run(context -> {
          assertThat(context).hasSingleBean(CassandraJournalSpi.class);
          assertThat(context).hasSingleBean(JournalSpi.class);
        });
  }

  @Test
  void doesNotCreateJournalSpiWhenDisabled() {
    new ApplicationContextRunner()
        .withPropertyValues("substrate.cassandra.journal.enabled=false")
        .withConfiguration(
            AutoConfigurations.of(
                CassandraAutoConfiguration.class, CassandraJournalAutoConfiguration.class))
        .withUserConfiguration(MockCqlSessionConfiguration.class)
        .run(context -> assertThat(context).doesNotHaveBean(CassandraJournalSpi.class));
  }

  @Test
  void cassandraJournalSuppressesInMemoryFallback() {
    new ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(
                CassandraAutoConfiguration.class,
                CassandraJournalAutoConfiguration.class,
                SubstrateAutoConfiguration.class))
        .withUserConfiguration(MockCqlSessionConfiguration.class)
        .run(context -> {
          assertThat(context).hasSingleBean(JournalSpi.class);
          assertThat(context.getBean(JournalSpi.class)).isInstanceOf(CassandraJournalSpi.class);
          assertThat(context).doesNotHaveBean(InMemoryJournalSpi.class);
        });
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Settings {

    private final ApplicationContextRunner application =
        new ApplicationContextRunner()
            .withConfiguration(
                AutoConfigurations.of(
                    CassandraAutoConfiguration.class, CassandraJournalAutoConfiguration.class))
            .withUserConfiguration(MockCqlSessionConfiguration.class);

    private static List<String> created(AssertableApplicationContext context) {
      ArgumentCaptor<SimpleStatement> statements = ArgumentCaptor.forClass(SimpleStatement.class);
      verify(context.getBean(CqlSession.class), atLeast(0)).execute(statements.capture());
      return statements.getAllValues().stream().map(SimpleStatement::getQuery).toList();
    }

    @Test
    void a_default_ttl_stops_the_start() {
      application
          .withPropertyValues("substrate.cassandra.journal.default-ttl=24h")
          .run(context ->
              assertThat(context)
                  .getFailure()
                  .hasStackTraceContaining("substrate.cassandra.journal.default-ttl")
                  .hasStackTraceContaining("Remove the property"));
    }

    @Test
    void both_tables_are_created_with_the_name_in_the_settings() {
      application
          .withPropertyValues("substrate.cassandra.journal.table-name=mine")
          .run(context ->
              assertThat(created(context))
                  .satisfiesExactly(
                      journals ->
                          assertThat(journals).startsWith("CREATE TABLE IF NOT EXISTS mine ("),
                      cleanup ->
                          assertThat(cleanup)
                              .startsWith("CREATE TABLE IF NOT EXISTS mine_cleanup (")));
    }

    @Test
    void no_table_is_created_if_the_application_does_it() {
      application
          .withPropertyValues("substrate.cassandra.journal.auto-create-schema=false")
          .run(context -> assertThat(created(context)).isEmpty());
    }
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
