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

import com.datastax.oss.driver.api.core.CqlIdentifier;
import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.config.DefaultDriverOption;
import com.datastax.oss.driver.api.core.config.DriverConfigLoader;
import java.net.InetSocketAddress;
import org.testcontainers.cassandra.CassandraContainer;

public final class CassandraTestContainer {

  public static final CassandraContainer INSTANCE =
      new CassandraContainer("cassandra:4.1")
          .withInitScript("cassandra-init.cql")
          .withStartupAttempts(3);

  static {
    INSTANCE.start();
  }

  private CassandraTestContainer() {}

  /** Opens a session in the keyspace of the tests, with the driver's defaults. */
  public static CqlSession session() {
    return session("SERIAL");
  }

  /** Opens a session with this consistency for lightweight transactions. */
  public static CqlSession session(String serialConsistency) {
    return CqlSession.builder()
        .addContactPoint(new InetSocketAddress(INSTANCE.getHost(), INSTANCE.getMappedPort(9042)))
        .withLocalDatacenter("datacenter1")
        .withKeyspace(CqlIdentifier.fromCql("substrate_test"))
        .withConfigLoader(
            DriverConfigLoader.programmaticBuilder()
                .withString(DefaultDriverOption.REQUEST_SERIAL_CONSISTENCY, serialConsistency)
                .build())
        .build();
  }
}
