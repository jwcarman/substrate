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
package org.jwcarman.substrate.redis;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import org.testcontainers.containers.GenericContainer;

public final class RedisTestContainer {

  public static final GenericContainer<?> INSTANCE =
      new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

  static {
    INSTANCE.start();
  }

  private RedisTestContainer() {}

  /** A client for the caller to shut down. */
  public static RedisClient client() {
    return RedisClient.create(RedisURI.create(INSTANCE.getHost(), INSTANCE.getFirstMappedPort()));
  }
}
