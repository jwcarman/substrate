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

import com.datastax.oss.driver.api.core.ConsistencyLevel;
import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.DefaultConsistencyLevel;
import com.datastax.oss.driver.api.core.config.DefaultDriverOption;
import com.datastax.oss.driver.api.core.cql.SimpleStatement;

/**
 * How many of Cassandra's nodes have to take part. Substrate always asks for a quorum, whatever the
 * driver's default is. Otherwise a read could miss what has been written.
 *
 * @param regular the consistency level of reads and writes
 * @param serial the consistency level of a lightweight transaction's condition
 */
public record CassandraConsistency(ConsistencyLevel regular, ConsistencyLevel serial) {

  /**
   * Asks for a quorum of all nodes, or of those in one data center if the driver's serial
   * consistency is {@code LOCAL_SERIAL}.
   *
   * @param session the session whose settings count
   * @return the consistency levels for its statements
   */
  public static CassandraConsistency of(CqlSession session) {
    boolean local =
        DefaultConsistencyLevel.LOCAL_SERIAL
            .name()
            .equals(
                session
                    .getContext()
                    .getConfig()
                    .getDefaultProfile()
                    .getString(DefaultDriverOption.REQUEST_SERIAL_CONSISTENCY));
    return local
        ? new CassandraConsistency(ConsistencyLevel.LOCAL_QUORUM, ConsistencyLevel.LOCAL_SERIAL)
        : new CassandraConsistency(ConsistencyLevel.QUORUM, ConsistencyLevel.SERIAL);
  }

  /**
   * Makes a statement that has these consistency levels.
   *
   * @param cql the statement's text
   * @return the statement
   */
  public SimpleStatement statement(String cql) {
    return SimpleStatement.newInstance(cql)
        .setConsistencyLevel(regular)
        .setSerialConsistencyLevel(serial);
  }
}
