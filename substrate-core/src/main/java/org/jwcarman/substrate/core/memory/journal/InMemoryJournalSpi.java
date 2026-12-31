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
package org.jwcarman.substrate.core.memory.journal;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jwcarman.substrate.core.journal.AbstractJournalSpi;
import org.jwcarman.substrate.core.journal.JournalIdOrder;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.journal.JournalAlreadyExistsException;
import org.jwcarman.substrate.journal.JournalCompletedException;
import org.jwcarman.substrate.journal.JournalExpiredException;

/**
 * In-process {@link org.jwcarman.substrate.core.journal.JournalSpi} fallback, and the reference
 * implementation of the journal lifecycle: inactivity and retention leases, per-entry TTLs, and
 * tombstones so a read just after a journal dies reports the expiry rather than an empty journal.
 * State dies with the JVM.
 */
public class InMemoryJournalSpi extends AbstractJournalSpi {

  private static final int DEFAULT_MAX_LEN = 100_000;

  private sealed interface State permits Active, Completed {
    String token();

    boolean isDead(Instant now);

    BoundedEntryList entries();
  }

  private record Active(
      String token, Instant lastAppendAt, Duration inactivityTtl, BoundedEntryList entries)
      implements State {
    @Override
    public boolean isDead(Instant now) {
      return now.isAfter(lastAppendAt.plus(inactivityTtl));
    }
  }

  private record Completed(
      String token, Instant completedAt, Duration retentionTtl, BoundedEntryList entries)
      implements State {
    @Override
    public boolean isDead(Instant now) {
      // Duration.ZERO means "retain without a TTL", matching the Cassandra, Redis, MongoDB and
      // DynamoDB journal SPIs. See TtlBounds.
      return !retentionTtl.isZero() && now.isAfter(completedAt.plus(retentionTtl));
    }
  }

  private static final Duration TOMBSTONE_GRACE = Duration.ofMinutes(5);

  private final ConcurrentMap<String, State> store = new ConcurrentHashMap<>();
  private final ConcurrentMap<String, Instant> tombstones = new ConcurrentHashMap<>();
  private final int maxLen;
  private final AtomicLong counter = new AtomicLong(0);

  /** Creates an empty in-memory journal store bounded at 100,000 entries per journal. */
  public InMemoryJournalSpi() {
    this(DEFAULT_MAX_LEN);
  }

  /**
   * Creates an empty in-memory journal store with an explicit per-journal entry bound.
   *
   * @param maxLen the maximum entries retained per journal; older entries are dropped first
   */
  public InMemoryJournalSpi(int maxLen) {
    super("substrate:journal:");
    this.maxLen = maxLen;
  }

  @Override
  public JournalRef create(String key, Duration inactivityTtl) {
    Instant now = Instant.now();
    String token = UUID.randomUUID().toString();
    State newState = new Active(token, now, inactivityTtl, new BoundedEntryList(maxLen));
    State existing = store.putIfAbsent(key, newState);
    if (existing != null) {
      if (!existing.isDead(now)) {
        throw new JournalAlreadyExistsException(key);
      }
      // Dead journal — replace it
      store.put(key, newState);
    }
    return new JournalRef(key, token);
  }

  @Override
  public String append(JournalRef journal, byte[] data, Duration entryTtl) {
    String key = journal.key();
    Instant now = Instant.now();
    String entryId = counter.incrementAndGet() + "-0";
    Instant expiresAt = expiryOf(now, entryTtl);
    RawJournalEntry entry = new RawJournalEntry(entryId, key, data, now);

    store.compute(
        key,
        (k, state) -> {
          if (state == null || !isAt(journal, state) || state.isDead(now)) {
            throw new JournalExpiredException(k);
          }
          return switch (state) {
            case Active active -> {
              active.entries().add(entry, expiresAt);
              yield new Active(active.token(), now, active.inactivityTtl(), active.entries());
            }
            case Completed _ -> throw new JournalCompletedException(k);
          };
        });

    return entryId;
  }

  @Override
  public Comparator<String> idOrder() {
    return JournalIdOrder.byNumberAndSequence();
  }

  @Override
  public List<RawJournalEntry> readAfter(JournalRef journal, String afterId) {
    String key = journal.key();
    Instant now = Instant.now();
    State state = store.get(key);
    if (state == null) {
      throwIfTombstoned(key, now);
      return List.of();
    }
    if (!isAt(journal, state)) {
      throw new JournalExpiredException(key);
    }
    if (state.isDead(now)) {
      tombstone(key, now);
      store.remove(key, state);
      throw new JournalExpiredException(key);
    }
    long cursor = parseId(afterId);
    return state.entries().snapshot().stream()
        .filter(e -> parseId(e.entry().id()) > cursor && e.expiresAt().isAfter(now))
        .map(TimedEntry::entry)
        .toList();
  }

  @Override
  public List<RawJournalEntry> readLast(JournalRef journal, int count) {
    String key = journal.key();
    Instant now = Instant.now();
    State state = store.get(key);
    if (state == null) {
      throwIfTombstoned(key, now);
      return List.of();
    }
    if (!isAt(journal, state)) {
      throw new JournalExpiredException(key);
    }
    if (state.isDead(now)) {
      tombstone(key, now);
      store.remove(key, state);
      throw new JournalExpiredException(key);
    }
    List<RawJournalEntry> live =
        state.entries().snapshot().stream()
            .filter(e -> e.expiresAt().isAfter(now))
            .map(TimedEntry::entry)
            .toList();
    int start = Math.max(0, live.size() - count);
    return List.copyOf(live.subList(start, live.size()));
  }

  private void tombstone(String key, Instant diedAt) {
    tombstones.put(key, diedAt);
  }

  private void throwIfTombstoned(String key, Instant now) {
    Instant diedAt = tombstones.get(key);
    if (diedAt == null) {
      return;
    }
    if (now.isAfter(diedAt.plus(TOMBSTONE_GRACE))) {
      tombstones.remove(key, diedAt);
      return;
    }
    throw new JournalExpiredException(key);
  }

  @Override
  public void complete(JournalRef journal, Duration retentionTtl) {
    String key = journal.key();
    Instant now = Instant.now();
    store.compute(
        key,
        (k, state) -> {
          if (state == null || !isAt(journal, state) || state.isDead(now)) {
            throw new JournalExpiredException(k);
          }
          return switch (state) {
            case Active active ->
                new Completed(active.token(), now, retentionTtl, active.entries());
            case Completed completed ->
                new Completed(
                    completed.token(), completed.completedAt(), retentionTtl, completed.entries());
          };
        });
  }

  @Override
  public Optional<JournalRef> find(String key) {
    Instant now = Instant.now();
    return Optional.ofNullable(store.get(key))
        .filter(state -> !state.isDead(now))
        .map(state -> new JournalRef(key, state.token()));
  }

  @Override
  public boolean isComplete(JournalRef journal) {
    Instant now = Instant.now();
    State state = store.get(journal.key());
    return state instanceof Completed && isAt(journal, state) && !state.isDead(now);
  }

  @Override
  public int sweep(int maxToSweep) {
    Instant now = Instant.now();
    int removed = 0;
    var iterator = store.entrySet().iterator();
    while (iterator.hasNext() && removed < maxToSweep) {
      var entry = iterator.next();
      if (entry.getValue().isDead(now)) {
        tombstone(entry.getKey(), now);
        iterator.remove();
        removed++;
      }
    }
    var tombIter = tombstones.entrySet().iterator();
    while (tombIter.hasNext()) {
      var tomb = tombIter.next();
      if (now.isAfter(tomb.getValue().plus(TOMBSTONE_GRACE))) {
        tombIter.remove();
      }
    }
    return removed;
  }

  @Override
  public boolean delete(JournalRef journal) {
    String key = journal.key();
    State state = store.get(key);
    if (state == null || !isAt(journal, state) || !store.remove(key, state)) {
      return false;
    }
    tombstone(key, Instant.now());
    return true;
  }

  /**
   * Resolves an entry's expiry instant, reading {@code Duration.ZERO} as "store this entry without
   * a TTL" — the same meaning the Cassandra, Redis, MongoDB and DynamoDB journal SPIs give it. See
   * {@code TtlBounds}.
   */
  private static Instant expiryOf(Instant now, Duration entryTtl) {
    return entryTtl.isZero() ? Instant.MAX : now.plus(entryTtl);
  }

  private static boolean isAt(JournalRef journal, State state) {
    return state.token().equals(journal.token());
  }

  private static long parseId(String id) {
    int dash = id.indexOf('-');
    return Long.parseLong(dash >= 0 ? id.substring(0, dash) : id);
  }

  record TimedEntry(RawJournalEntry entry, Instant expiresAt) {}

  static final class BoundedEntryList {

    private final int maxSize;
    private final LinkedList<TimedEntry> entries = new LinkedList<>();

    BoundedEntryList(int maxSize) {
      this.maxSize = maxSize;
    }

    synchronized void add(RawJournalEntry entry, Instant expiresAt) {
      Instant now = Instant.now();
      entries.removeIf(e -> e.expiresAt().isBefore(now));

      entries.addLast(new TimedEntry(entry, expiresAt));
      while (entries.size() > maxSize) {
        entries.removeFirst();
      }
    }

    synchronized int removeExpired(Instant now, int max) {
      int removed = 0;
      var iterator = entries.iterator();
      while (iterator.hasNext() && removed < max) {
        if (iterator.next().expiresAt().isBefore(now)) {
          iterator.remove();
          removed++;
        }
      }
      return removed;
    }

    synchronized List<TimedEntry> snapshot() {
      return new ArrayList<>(entries);
    }
  }
}
