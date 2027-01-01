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

import com.hazelcast.cluster.Member;
import com.hazelcast.config.EvictionPolicy;
import com.hazelcast.config.InMemoryFormat;
import com.hazelcast.config.InvalidConfigurationException;
import com.hazelcast.config.MapConfig;
import com.hazelcast.core.HazelcastInstance;
import java.util.ArrayList;
import java.util.List;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

/** How the map that holds the journals has to be configured. */
final class JournalMap {

  private static final Log log = LogFactory.getLog(JournalMap.class);

  private static final String NEEDS =
      "It needs the in-memory format OBJECT, and no eviction, time to live or idle time.";

  private JournalMap() {}

  /**
   * Configures the map, unless the application has done so itself.
   *
   * <p>Journals have to stay objects. Otherwise every append reads and writes all of its journal.
   *
   * @throws IllegalStateException if the application's own configuration doesn't suit journals
   */
  static void configure(HazelcastInstance hazelcast, String name) {
    MapConfig suitable = new MapConfig(name).setInMemoryFormat(InMemoryFormat.OBJECT);
    if (hazelcast.getLocalEndpoint() instanceof Member) {
      MapConfig present = hazelcast.getConfig().getMapConfigOrNull(name);
      if (present == null) {
        hazelcast.getConfig().addMapConfig(suitable);
      } else {
        requireSuitable(name, present);
      }
    } else {
      configureFromClient(hazelcast, suitable);
    }
  }

  /** A client can add a configuration, but not see the one that is there. */
  private static void configureFromClient(HazelcastInstance client, MapConfig suitable) {
    try {
      client.getConfig().addMapConfig(suitable);
    } catch (InvalidConfigurationException e) {
      log.warn(
          "The Hazelcast map '%s' has a configuration of its own, which a client can't check. %s"
              .formatted(suitable.getName(), NEEDS),
          e);
    }
  }

  private static void requireSuitable(String name, MapConfig config) {
    List<String> problems = new ArrayList<>();
    if (config.getInMemoryFormat() != InMemoryFormat.OBJECT) {
      problems.add("the in-memory format " + config.getInMemoryFormat());
    }
    if (config.getEvictionConfig().getEvictionPolicy() != EvictionPolicy.NONE) {
      problems.add("eviction");
    }
    if (config.getTimeToLiveSeconds() != 0) {
      problems.add("a time to live");
    }
    if (config.getMaxIdleSeconds() != 0) {
      problems.add("an idle time");
    }
    if (!problems.isEmpty()) {
      throw new IllegalStateException(
          "The Hazelcast map '%s' can't hold journals, because it is configured with %s. %s"
              .formatted(name, String.join(", ", problems), NEEDS));
    }
  }
}
