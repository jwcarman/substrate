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
package org.jwcarman.substrate.nats;

import io.nats.client.Connection;
import io.nats.client.Nats;
import java.io.IOException;
import org.testcontainers.containers.GenericContainer;

public final class NatsTestContainer extends GenericContainer<NatsTestContainer> {

  public static final NatsTestContainer INSTANCE = new NatsTestContainer();

  static {
    INSTANCE.start();
  }

  public NatsTestContainer() {
    this("2.15.4");
  }

  public NatsTestContainer(String version) {
    super("nats:" + version);
    withCommand("--jetstream");
    withExposedPorts(4222);
  }

  /** A connection for the caller to close. */
  public static Connection connect() throws IOException, InterruptedException {
    return Nats.connect(INSTANCE.url());
  }

  public String url() {
    return "nats://" + getHost() + ":" + getMappedPort(4222);
  }
}
