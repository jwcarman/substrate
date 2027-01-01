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
package org.jwcarman.substrate.mongodb;

import com.mongodb.ConnectionString;
import com.mongodb.MongoClientSettings;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.event.CommandListener;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.testcontainers.mongodb.MongoDBContainer;
import org.testcontainers.utility.DockerImageName;

/** A standalone server and a replica set with one member, each started when it is first used. */
public final class MongoDbTestContainer {

  private static final String DATABASE = "substrate_test";

  public static final MongoDBContainer INSTANCE = create();

  static {
    INSTANCE.start();
  }

  private MongoDbTestContainer() {}

  /** Returns a template for the standalone server. */
  public static MongoTemplate standalone() {
    return new MongoTemplate(MongoClients.create(INSTANCE.getConnectionString()), DATABASE);
  }

  /** Returns a template for the replica set. */
  public static MongoTemplate replicaSet() {
    return new MongoTemplate(ReplicaSet.CLIENT, DATABASE);
  }

  /** Returns a template for the replica set whose commands a listener hears of, before they go. */
  public static MongoTemplate replicaSet(CommandListener listener) {
    return replicaSet(listener, "");
  }

  /** Does the same with options for the connection string, such as {@code ?w=1}. */
  public static MongoTemplate replicaSet(CommandListener listener, String options) {
    MongoClientSettings settings =
        MongoClientSettings.builder()
            .applyConnectionString(
                new ConnectionString(ReplicaSet.CONTAINER.getReplicaSetUrl() + options))
            .addCommandListener(listener)
            .build();
    return new MongoTemplate(MongoClients.create(settings), DATABASE);
  }

  private static MongoDBContainer create() {
    return new MongoDBContainer(DockerImageName.parse("mongo:7"));
  }

  private static final class ReplicaSet {

    private static final MongoDBContainer CONTAINER = start();
    private static final MongoClient CLIENT = MongoClients.create(CONTAINER.getReplicaSetUrl());

    private static MongoDBContainer start() {
      MongoDBContainer container = create().withReplicaSet();
      // Lets a test tell the server to fail.
      container.withCommand("--replSet", "docker-rs", "--setParameter", "enableTestCommands=1");
      container.start();
      return container;
    }
  }
}
