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
package org.jwcarman.substrate.postgresql;

import com.zaxxer.hikari.HikariDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

public final class PostgresTestContainer {

  public static final PostgreSQLContainer INSTANCE = new PostgreSQLContainer("postgres:16-alpine");

  static {
    INSTANCE.start();
  }

  private PostgresTestContainer() {}

  /** A pool of ten connections, for the caller to close. */
  public static HikariDataSource pool() {
    HikariDataSource dataSource = new HikariDataSource();
    dataSource.setJdbcUrl(INSTANCE.getJdbcUrl());
    dataSource.setUsername(INSTANCE.getUsername());
    dataSource.setPassword(INSTANCE.getPassword());
    return dataSource;
  }
}
