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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import io.nats.client.Connection;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.jwcarman.substrate.nats.NatsAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.source.InvalidConfigurationPropertyValueException;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

@DisplayNameGeneration(ReplaceUnderscores.class)
class RemovedMaxAgeTest {

  private final ApplicationContextRunner contextRunner =
      new ApplicationContextRunner()
          .withBean(Connection.class, () -> mock(Connection.class))
          .withConfiguration(
              AutoConfigurations.of(
                  NatsAutoConfiguration.class, NatsJournalAutoConfiguration.class));

  @ParameterizedTest
  @ValueSource(
      strings = {"substrate.nats.journal.max-age=24h", "substrate.nats.journal.maxAge=24h"})
  void an_application_that_sets_it_does_not_start(String property) {
    contextRunner
        .withPropertyValues(property)
        .run(context ->
            assertThat(context)
                .getFailure()
                .rootCause()
                .isInstanceOf(InvalidConfigurationPropertyValueException.class)
                .hasMessageContaining("substrate.nats.journal.max-age")
                .hasMessageContaining("TTLs"));
  }

  @Test
  void an_application_without_nats_journals_still_starts() {
    contextRunner
        .withPropertyValues(
            "substrate.nats.journal.enabled=false", "substrate.nats.journal.max-age=24h")
        .run(context -> assertThat(context).hasNotFailed());
  }
}
