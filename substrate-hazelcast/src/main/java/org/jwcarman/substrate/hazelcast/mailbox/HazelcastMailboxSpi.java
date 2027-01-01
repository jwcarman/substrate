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
package org.jwcarman.substrate.hazelcast.mailbox;

import com.hazelcast.core.HazelcastInstance;
import com.hazelcast.map.IMap;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.jwcarman.substrate.core.mailbox.AbstractMailboxSpi;
import org.jwcarman.substrate.hazelcast.HazelcastTtl;
import org.jwcarman.substrate.mailbox.MailboxExpiredException;
import org.jwcarman.substrate.mailbox.MailboxFullException;

/**
 * Mailbox storage backed by a Hazelcast {@code IMap}.
 *
 * <p>Deliveries run on cluster members, so the class path of every member needs this module.
 */
public class HazelcastMailboxSpi extends AbstractMailboxSpi {

  private static final byte[] CREATED_MARKER = new byte[0];

  private final IMap<String, byte[]> map;

  public HazelcastMailboxSpi(HazelcastInstance hazelcastInstance, String prefix, String mapName) {
    super(prefix);
    this.map = hazelcastInstance.getMap(mapName);
  }

  @Override
  public void create(String key, Duration ttl) {
    map.put(key, CREATED_MARKER, HazelcastTtl.toMillis(ttl), TimeUnit.MILLISECONDS);
  }

  @Override
  public void deliver(String key, byte[] value) {
    switch (map.executeOnKey(key, new DeliverProcessor(value))) {
      case FULL -> throw new MailboxFullException(key);
      case EXPIRED -> throw new MailboxExpiredException(key);
      case DELIVERED -> {
        // Nothing left to do.
      }
    }
  }

  @Override
  public Optional<byte[]> get(String key) {
    byte[] value = map.get(key);
    if (value == null) {
      throw new MailboxExpiredException(key);
    }
    if (value.length == 0) {
      return Optional.empty();
    }
    return Optional.of(value);
  }

  @Override
  public void delete(String key) {
    map.remove(key);
  }

  @Override
  public boolean exists(String key) {
    return map.containsKey(key);
  }
}
