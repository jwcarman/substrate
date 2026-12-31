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
package org.jwcarman.substrate.rabbitmq;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.source.InvalidConfigurationPropertyValueException;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

@DisplayNameGeneration(ReplaceUnderscores.class)
class RemovedJournalPropertiesTest {

  private final ApplicationContextRunner contextRunner =
      new ApplicationContextRunner()
          .withConfiguration(AutoConfigurations.of(RabbitMqAutoConfiguration.class));

  @ParameterizedTest
  @ValueSource(
      strings = {
        "substrate.rabbitmq.journal.enabled=true",
        "substrate.rabbitmq.journal.prefix=app:",
        "substrate.rabbitmq.journal.max-age=1h",
        "substrate.rabbitmq.journal.maxLengthBytes=1024"
      })
  void an_application_that_configures_the_journal_does_not_start(String property) {
    contextRunner
        .withPropertyValues(property)
        .run(context ->
            assertThat(context)
                .getFailure()
                .rootCause()
                .isInstanceOf(InvalidConfigurationPropertyValueException.class)
                .hasMessageContaining("substrate.rabbitmq.journal.")
                .hasMessageContaining("no longer provides a Journal"));
  }

  @Test
  void an_application_that_switched_the_journal_off_still_starts() {
    contextRunner
        .withPropertyValues(
            "substrate.rabbitmq.journal.enabled=false", "substrate.rabbitmq.journal.prefix=app:")
        .run(context -> assertThat(context).hasNotFailed());
  }

  @Test
  void an_application_without_journal_properties_starts() {
    contextRunner.run(context -> assertThat(context).hasNotFailed());
  }
}
