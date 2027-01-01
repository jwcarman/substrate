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
package org.jwcarman.substrate.mongodb.journal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.jwcarman.substrate.mongodb.MongoDbAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.source.InvalidConfigurationPropertyValueException;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.mongodb.core.MongoTemplate;

@DisplayNameGeneration(ReplaceUnderscores.class)
class MongoDbJournalSettingsTest {

  private final ApplicationContextRunner contextRunner =
      new ApplicationContextRunner()
          .withBean(MongoTemplate.class, () -> mock(MongoTemplate.class, RETURNS_DEEP_STUBS))
          .withConfiguration(
              AutoConfigurations.of(
                  MongoDbAutoConfiguration.class, MongoDbJournalAutoConfiguration.class));

  @ParameterizedTest
  @ValueSource(strings = {"1h", "0"})
  void an_application_that_sets_the_removed_ttl_does_not_start(String ttl) {
    contextRunner
        .withPropertyValues("substrate.mongodb.journal.ttl=" + ttl)
        .run(context ->
            assertThat(context)
                .getFailure()
                .rootCause()
                .isInstanceOf(InvalidConfigurationPropertyValueException.class)
                .hasMessageContaining("substrate.mongodb.journal.ttl")
                .hasMessageContaining("the TTLs that the application gives them"));
  }

  @Test
  void an_application_without_mongodb_journals_still_starts() {
    contextRunner
        .withPropertyValues(
            "substrate.mongodb.journal.enabled=false", "substrate.mongodb.journal.ttl=1h")
        .run(context -> assertThat(context).hasNotFailed());
  }
}
