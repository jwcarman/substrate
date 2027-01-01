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
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.ThreadLocalRandom;
import org.jwcarman.substrate.core.journal.AbstractJournalSpi;
import org.jwcarman.substrate.core.journal.JournalIdOrder;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.hazelcast.journal.JournalProcessor.Outcome;
import org.jwcarman.substrate.hazelcast.journal.JournalProcessor.Page;
import org.jwcarman.substrate.hazelcast.journal.JournalProcessor.Status;
import org.jwcarman.substrate.journal.JournalAlreadyExistsException;
import org.jwcarman.substrate.journal.JournalCompletedException;
import org.jwcarman.substrate.journal.JournalExpiredException;

/**
 * Journals in a Hazelcast map, each in one entry of it. Every operation runs on the member that
 * owns the journal, one after the other. So the members need this class on their class path, which
 * they have if they run inside the application.
 */
public class HazelcastJournalSpi extends AbstractJournalSpi {

  private final IMap<String, StoredJournal> journals;
  private final int maxEntries;

  /** The last appends of writers that have none under way. */
  private final Deque<AppendId> idle = new ConcurrentLinkedDeque<>();

  /**
   * Creates the backend.
   *
   * @param hazelcast a member or a client of the cluster
   * @param prefix what the keys of journals begin with
   * @param mapName the map that holds the journals. It should have the in-memory format {@code
   *     OBJECT}; with another one, appends get slower as their journal gets longer.
   * @param maxEntries how many entries to keep of each journal; the oldest go first
   * @throws IllegalArgumentException if {@code maxEntries} is less than 1
   */
  public HazelcastJournalSpi(
      HazelcastInstance hazelcast, String prefix, String mapName, int maxEntries) {
    super(prefix);
    if (maxEntries < 1) {
      throw new IllegalArgumentException("maxEntries must be at least 1, not " + maxEntries);
    }
    this.journals = hazelcast.getMap(mapName);
    this.maxEntries = maxEntries;
  }

  @Override
  public JournalRef create(String key, Duration inactivityTtl) {
    Outcome created = journals.executeOnKey(key, new CreateProcessor(newRequest(), inactivityTtl));
    if (created.status() == Status.TAKEN) {
      throw new JournalAlreadyExistsException(key);
    }
    return refer(key, created);
  }

  @Override
  public Optional<JournalRef> find(String key) {
    Outcome found = journals.executeOnKey(key, new LookProcessor());
    return found.status() == Status.GONE ? Optional.empty() : Optional.of(refer(key, found));
  }

  @Override
  public String append(JournalRef journal, byte[] data, Duration entryTtl) {
    AppendId append =
        Optional.ofNullable(idle.pollFirst()).map(AppendId::next).orElseGet(AppendId::ofNewWriter);
    Outcome appended =
        journals.executeOnKey(
            journal.key(),
            new AppendProcessor(startOf(journal), append, data.clone(), entryTtl, maxEntries));
    // Not after an error: Hazelcast may still be sending the append.
    idle.addFirst(append);
    requireLive(journal, appended.status());
    if (appended.status() == Status.COMPLETED) {
      throw new JournalCompletedException(journal.key());
    }
    return Long.toString(appended.value());
  }

  @Override
  public Comparator<String> idOrder() {
    return JournalIdOrder.byNumber();
  }

  @Override
  public List<RawJournalEntry> readAfter(JournalRef journal, String afterId) {
    return read(journal, ReadProcessor.after(startOf(journal), Long.parseLong(afterId))).stream()
        .map(entry -> raw(journal, entry))
        .toList();
  }

  @Override
  public List<RawJournalEntry> readLast(JournalRef journal, int count) {
    Deque<RawJournalEntry> entries = new ArrayDeque<>();
    long position = Long.MAX_VALUE;
    List<StoredEntry> page;
    do {
      page =
          read(journal, ReadProcessor.before(startOf(journal), position, count - entries.size()));
      for (StoredEntry entry : page.reversed()) {
        entries.addFirst(raw(journal, entry));
        position = entry.id();
      }
    } while (!page.isEmpty() && entries.size() < count);
    return new ArrayList<>(entries);
  }

  private List<StoredEntry> read(JournalRef journal, ReadProcessor processor) {
    Page page = journals.executeOnKey(journal.key(), processor);
    requireLive(journal, page.status());
    return page.entries();
  }

  @Override
  public void complete(JournalRef journal, Duration retentionTtl) {
    Outcome completed =
        journals.executeOnKey(journal.key(), new CompleteProcessor(startOf(journal), retentionTtl));
    requireLive(journal, completed.status());
  }

  @Override
  public boolean isComplete(JournalRef journal) {
    Outcome found = journals.executeOnKey(journal.key(), new LookProcessor());
    requireLive(journal, found.value() == startOf(journal) ? found.status() : Status.GONE);
    return found.status() == Status.COMPLETED;
  }

  @Override
  public boolean delete(JournalRef journal) {
    return journals.executeOnKey(
        journal.key(), new DeleteProcessor(startOf(journal), newRequest()));
  }

  private static void requireLive(JournalRef journal, Status status) {
    if (status == Status.GONE) {
      throw new JournalExpiredException(journal.key());
    }
  }

  private static JournalRef refer(String key, Outcome found) {
    return new JournalRef(key, Long.toString(found.value()));
  }

  /** No journal starts at 0, so that is what a reference to none gets. */
  private static long startOf(JournalRef journal) {
    return journal.token().isEmpty() ? 0 : Long.parseLong(journal.token());
  }

  /** Tells one call from all others, in case Hazelcast sends it twice. */
  private static long newRequest() {
    return ThreadLocalRandom.current().nextLong();
  }

  private static RawJournalEntry raw(JournalRef journal, StoredEntry entry) {
    return new RawJournalEntry(
        Long.toString(entry.id()), journal.key(), entry.data(), Instant.ofEpochMilli(entry.time()));
  }
}
