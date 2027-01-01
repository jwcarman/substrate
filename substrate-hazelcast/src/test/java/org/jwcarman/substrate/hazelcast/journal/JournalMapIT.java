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
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

import com.hazelcast.config.EvictionPolicy;
import com.hazelcast.config.InMemoryFormat;
import com.hazelcast.config.MapConfig;
import com.hazelcast.core.HazelcastInstance;
import java.time.Duration;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.jwcarman.substrate.hazelcast.TestCluster;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@DisplayNameGeneration(ReplaceUnderscores.class)
@ExtendWith(OutputCaptureExtension.class)
class JournalMapIT {

  private static final String MAP = "journals";

  private final TestCluster cluster = new TestCluster();

  @AfterEach
  void stop() {
    cluster.close();
  }

  private static MapConfig suitable(String name) {
    return new MapConfig(name).setInMemoryFormat(InMemoryFormat.OBJECT);
  }

  private static MapConfig configOf(HazelcastInstance member) {
    return member.getConfig().findMapConfig(MAP);
  }

  @Test
  void a_member_configures_the_map_for_the_whole_cluster() {
    HazelcastInstance first = cluster.member();
    HazelcastInstance second = cluster.member();

    JournalMap.configure(first, MAP);
    JournalMap.configure(second, MAP);

    for (HazelcastInstance member : new HazelcastInstance[] {first, second}) {
      assertThat(configOf(member).getInMemoryFormat()).isEqualTo(InMemoryFormat.OBJECT);
      assertThat(configOf(member).getEvictionConfig().getEvictionPolicy())
          .isEqualTo(EvictionPolicy.NONE);
      assertThat(configOf(member).getBackupCount()).isEqualTo(1);
    }
  }

  @Test
  void a_client_configures_the_map_for_the_whole_cluster(CapturedOutput output) {
    HazelcastInstance member = cluster.member();
    HazelcastInstance client = cluster.client();

    JournalMap.configure(client, MAP);
    JournalMap.configure(client, MAP);

    assertThat(configOf(member).getInMemoryFormat()).isEqualTo(InMemoryFormat.OBJECT);
    assertThat(output).doesNotContain("has a configuration of its own");
  }

  @Test
  void the_applications_own_configuration_is_used() {
    for (String name : new String[] {MAP, "jour*"}) {
      HazelcastInstance member =
          cluster.member(config -> config.addMapConfig(suitable(name).setBackupCount(2)));

      JournalMap.configure(member, MAP);

      assertThat(configOf(member).getBackupCount()).isEqualTo(2);
    }
  }

  static Stream<Arguments> unsuitable() {
    MapConfig evicting = suitable(MAP);
    evicting.getEvictionConfig().setEvictionPolicy(EvictionPolicy.LRU).setSize(1_000);
    return Stream.of(
        Arguments.of(new MapConfig(MAP), "OBJECT"),
        Arguments.of(evicting, "eviction"),
        Arguments.of(suitable(MAP).setTimeToLiveSeconds(60), "time to live"),
        Arguments.of(suitable(MAP).setMaxIdleSeconds(60), "idle"));
  }

  @ParameterizedTest
  @MethodSource("unsuitable")
  void a_configuration_that_would_lose_or_slow_down_journals_is_refused(
      MapConfig config, String reason) {
    HazelcastInstance member = cluster.member(settings -> settings.addMapConfig(config));

    assertThatIllegalStateException()
        .isThrownBy(() -> JournalMap.configure(member, MAP))
        .withMessageContaining("'journals'")
        .withMessageContaining(reason);
  }

  @Test
  void a_client_warns_about_a_configuration_that_it_cannot_check(CapturedOutput output) {
    cluster.member(config -> config.addMapConfig(suitable(MAP).setBackupCount(2)));
    HazelcastInstance client = cluster.client();

    assertThatCode(() -> JournalMap.configure(client, MAP)).doesNotThrowAnyException();

    assertThat(output).contains("'journals' has a configuration of its own").contains("OBJECT");
    HazelcastJournalSpi spi = new HazelcastJournalSpi(client, "", MAP, 10);
    assertThat(spi.create("name", Duration.ofHours(1))).isNotNull();
  }
}
