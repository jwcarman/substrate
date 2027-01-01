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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.hazelcast.config.Config;
import com.hazelcast.core.HazelcastInstance;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.jwcarman.substrate.hazelcast.HazelcastAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.source.InvalidConfigurationPropertyValueException;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

@DisplayNameGeneration(ReplaceUnderscores.class)
class HazelcastJournalSettingsTest {

  private final ApplicationContextRunner contextRunner =
      new ApplicationContextRunner()
          .withBean(HazelcastInstance.class, HazelcastJournalSettingsTest::hazelcast)
          .withConfiguration(
              AutoConfigurations.of(
                  HazelcastAutoConfiguration.class, HazelcastJournalAutoConfiguration.class));

  private static HazelcastInstance hazelcast() {
    HazelcastInstance hazelcast = mock(HazelcastInstance.class);
    when(hazelcast.getConfig()).thenReturn(new Config());
    return hazelcast;
  }

  @ParameterizedTest
  @CsvSource({
    "substrate.hazelcast.journal.ringbuffer-ttl=1h, ringbuffer-ttl, TTLs",
    "substrate.hazelcast.journal.ringbufferTtl=1h, ringbuffer-ttl, TTLs",
    "substrate.hazelcast.journal.ringbuffer-capacity=10, ringbuffer-capacity, max-entries",
    "substrate.hazelcast.journal.ringbufferCapacity=10, ringbuffer-capacity, max-entries"
  })
  void an_application_that_sets_a_removed_property_does_not_start(
      String property, String name, String advice) {
    contextRunner
        .withPropertyValues(property)
        .run(context ->
            assertThat(context)
                .getFailure()
                .rootCause()
                .isInstanceOf(InvalidConfigurationPropertyValueException.class)
                .hasMessageContaining("substrate.hazelcast.journal." + name)
                .hasMessageContaining(advice));
  }

  @Test
  void an_application_without_hazelcast_journals_still_starts() {
    contextRunner
        .withPropertyValues(
            "substrate.hazelcast.journal.enabled=false",
            "substrate.hazelcast.journal.ringbuffer-ttl=1h")
        .run(context -> assertThat(context).hasNotFailed());
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1})
  void a_journal_has_to_hold_an_entry(int maxEntries) {
    contextRunner
        .withPropertyValues("substrate.hazelcast.journal.max-entries=" + maxEntries)
        .run(context ->
            assertThat(context)
                .getFailure()
                .rootCause()
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("maxEntries"));
  }

  @Test
  void the_map_can_have_another_name() {
    contextRunner
        .withPropertyValues("substrate.hazelcast.journal.map-name=mine")
        .run(context ->
            assertThat(context.getBean(HazelcastInstance.class).getConfig().getMapConfigs())
                .containsKey("mine"));
  }
}
