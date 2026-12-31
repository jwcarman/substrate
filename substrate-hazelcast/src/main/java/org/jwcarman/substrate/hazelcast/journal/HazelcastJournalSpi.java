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

import com.hazelcast.core.HazelcastInstance;
import com.hazelcast.map.IMap;
import com.hazelcast.ringbuffer.Ringbuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.jwcarman.substrate.core.journal.AbstractJournalSpi;
import org.jwcarman.substrate.core.journal.JournalIdOrder;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import tools.jackson.databind.ObjectMapper;

public class HazelcastJournalSpi extends AbstractJournalSpi {

  private static final String COMPLETED_MAP_NAME = "substrate-journal-completed";

  /** Hazelcast rejects a single ringbuffer read of more entries than this. */
  private static final int MAX_RINGBUFFER_READ = 1000;

  private final HazelcastInstance hazelcast;
  private final ObjectMapper objectMapper;
  private final int batchSize;

  public HazelcastJournalSpi(
      HazelcastInstance hazelcast, ObjectMapper objectMapper, String prefix, int batchSize) {
    super(prefix);
    this.hazelcast = hazelcast;
    this.objectMapper = objectMapper;
    this.batchSize = batchSize;
  }

  /** Does nothing: a journal exists from its first entry. */
  @Override
  public JournalRef create(String key, Duration inactivityTtl) {
    return JournalRef.untold(key);
  }

  @Override
  public String append(JournalRef journal, byte[] data, Duration ttl) {
    String key = journal.key();
    Ringbuffer<String> ringbuffer = hazelcast.getRingbuffer(key);
    String json = serialize(data);
    long sequence = ringbuffer.add(json);
    return String.valueOf(sequence);
  }

  @Override
  public Comparator<String> idOrder() {
    return JournalIdOrder.byNumber();
  }

  @Override
  public List<RawJournalEntry> readAfter(JournalRef journal, String afterId) {
    String key = journal.key();
    Ringbuffer<String> ringbuffer = hazelcast.getRingbuffer(key);
    long startSequence = Long.parseLong(afterId) + 1;
    long tailSequence = ringbuffer.tailSequence();

    if (startSequence > tailSequence || tailSequence == -1) {
      return List.of();
    }

    long headSequence = ringbuffer.headSequence();
    long readFrom = Math.max(startSequence, headSequence);
    int count = (int) Math.min(tailSequence - readFrom + 1, batchSize);
    return readRange(ringbuffer, key, readFrom, count);
  }

  @Override
  public List<RawJournalEntry> readLast(JournalRef journal, int count) {
    String key = journal.key();
    Ringbuffer<String> ringbuffer = hazelcast.getRingbuffer(key);
    long tailSequence = ringbuffer.tailSequence();

    if (tailSequence == -1) {
      return List.of();
    }

    long headSequence = ringbuffer.headSequence();
    long startSequence = Math.max(headSequence, tailSequence - count + 1);
    int readCount = (int) (tailSequence - startSequence + 1);
    return readRange(ringbuffer, key, startSequence, readCount);
  }

  /**
   * Reads {@code count} entries from {@code from} on, in as many ringbuffer reads as that takes. If
   * one fails, returns the entries read before it, and the next read carries on from there. Fails
   * if there are none: an empty result would say that there is nothing to read.
   */
  private List<RawJournalEntry> readRange(
      Ringbuffer<String> ringbuffer, String key, long from, int count) {
    List<RawJournalEntry> entries = new ArrayList<>();
    try {
      while (entries.size() < count) {
        long start = from + entries.size();
        int size = Math.min(count - entries.size(), MAX_RINGBUFFER_READ);
        var resultSet = ringbuffer.readManyAsync(start, 0, size, null).toCompletableFuture().join();
        if (resultSet.readCount() == 0) {
          break;
        }
        for (int i = 0; i < resultSet.readCount(); i++) {
          entries.add(deserialize(resultSet.get(i), key, String.valueOf(start + i)));
        }
      }
    } catch (RuntimeException e) {
      if (entries.isEmpty()) {
        throw e;
      }
      // Keep what was read before the failure.
    }
    return entries;
  }

  @Override
  public void complete(JournalRef journal, Duration retentionTtl) {
    String key = journal.key();
    IMap<String, Boolean> completedMap = hazelcast.getMap(COMPLETED_MAP_NAME);
    if (retentionTtl != null && !retentionTtl.isZero()) {
      completedMap.put(
          key, Boolean.TRUE, retentionTtl.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
    } else {
      completedMap.put(key, Boolean.TRUE);
    }
  }

  @Override
  public boolean isComplete(JournalRef journal) {
    String key = journal.key();
    IMap<String, Boolean> completedMap = hazelcast.getMap(COMPLETED_MAP_NAME);
    return Boolean.TRUE.equals(completedMap.get(key));
  }

  @Override
  public Optional<JournalRef> find(String key) {
    return exists(key) ? Optional.of(JournalRef.untold(key)) : Optional.empty();
  }

  private boolean exists(String key) {
    IMap<String, Boolean> completedMap = hazelcast.getMap(COMPLETED_MAP_NAME);
    if (completedMap.containsKey(key)) {
      return true;
    }
    for (var obj : hazelcast.getDistributedObjects()) {
      if (obj instanceof Ringbuffer<?> rb && key.equals(rb.getName())) {
        return rb.tailSequence() >= 0;
      }
    }
    return false;
  }

  @Override
  public boolean delete(JournalRef journal) {
    String key = journal.key();
    Ringbuffer<String> ringbuffer = hazelcast.getRingbuffer(key);
    ringbuffer.destroy();
    IMap<String, Boolean> completedMap = hazelcast.getMap(COMPLETED_MAP_NAME);
    completedMap.remove(key);
    return true;
  }

  private String serialize(byte[] data) {
    try {
      StoredEntry entry =
          new StoredEntry(Base64.getEncoder().encodeToString(data), Instant.now().toString());
      return objectMapper.writeValueAsString(entry);
    } catch (tools.jackson.core.JacksonException e) {
      throw new IllegalStateException("Failed to serialize journal entry", e);
    }
  }

  private RawJournalEntry deserialize(String json, String key, String id) {
    try {
      StoredEntry stored = objectMapper.readValue(json, StoredEntry.class);
      byte[] data = Base64.getDecoder().decode(stored.data());
      return new RawJournalEntry(id, key, data, Instant.parse(stored.timestamp()));
    } catch (tools.jackson.core.JacksonException e) {
      throw new IllegalStateException("Failed to deserialize journal entry", e);
    }
  }

  record StoredEntry(String data, String timestamp) {}
}
