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
package org.jwcarman.substrate.hazelcast;

import com.hazelcast.client.HazelcastClient;
import com.hazelcast.client.config.ClientConfig;
import com.hazelcast.cluster.Address;
import com.hazelcast.config.Config;
import com.hazelcast.config.JoinConfig;
import com.hazelcast.core.Hazelcast;
import com.hazelcast.core.HazelcastInstance;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/** A cluster of its own, whose members are in this JVM and find each other by address. */
public final class TestCluster implements AutoCloseable {

  private final String name = "substrate-test-" + UUID.randomUUID();
  private final List<HazelcastInstance> instances = new ArrayList<>();
  private final List<String> addresses = new ArrayList<>();

  public HazelcastInstance member() {
    return member(_ -> {});
  }

  public HazelcastInstance member(Consumer<Config> settings) {
    Config config = new Config();
    config.setClusterName(name);
    config.setProperty("hazelcast.socket.bind.any", "false");
    config.getNetworkConfig().getInterfaces().setEnabled(true).addInterface("127.0.0.1");
    JoinConfig join = config.getNetworkConfig().getJoin();
    join.getAutoDetectionConfig().setEnabled(false);
    join.getTcpIpConfig().setEnabled(true).setMembers(addresses);
    settings.accept(config);
    HazelcastInstance member = Hazelcast.newHazelcastInstance(config);
    instances.add(member);
    Address address = member.getCluster().getLocalMember().getAddress();
    addresses.add(address.getHost() + ":" + address.getPort());
    return member;
  }

  public HazelcastInstance client() {
    ClientConfig config = new ClientConfig();
    config.setClusterName(name);
    config.getNetworkConfig().setAddresses(addresses);
    HazelcastInstance client = HazelcastClient.newHazelcastClient(config);
    instances.add(client);
    return client;
  }

  @Override
  public void close() {
    instances.reversed().forEach(instance -> instance.getLifecycleService().terminate());
  }
}
