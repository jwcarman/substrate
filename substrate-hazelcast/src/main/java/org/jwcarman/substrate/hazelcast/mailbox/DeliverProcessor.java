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

import com.hazelcast.map.EntryProcessor;
import com.hazelcast.map.ExtendedMapEntry;
import java.io.Serializable;
import java.util.Map;

/**
 * Puts a value into a mailbox that has none, as a single operation on the member that owns the
 * mailbox.
 *
 * <p>This exists because {@code IMap.replace} discards the entry's TTL, and the mailbox would never
 * expire.
 */
class DeliverProcessor
    implements EntryProcessor<String, byte[], DeliverProcessor.Result>, Serializable {

  private static final long serialVersionUID = 1L;

  enum Result {
    DELIVERED,
    FULL,
    EXPIRED
  }

  private final byte[] value;

  DeliverProcessor(byte[] value) {
    this.value = value;
  }

  @Override
  public Result process(Map.Entry<String, byte[]> entry) {
    byte[] present = entry.getValue();
    if (present == null) {
      return Result.EXPIRED;
    }
    if (present.length > 0) {
      return Result.FULL;
    }
    if (entry instanceof ExtendedMapEntry<String, byte[]> extended) {
      extended.setValueWithoutChangingExpiryTime(value);
      return Result.DELIVERED;
    }
    throw new IllegalStateException(
        "Hazelcast entry can't keep its expiry time: " + entry.getClass());
  }
}
