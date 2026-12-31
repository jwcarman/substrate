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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Predicate;
import org.jwcarman.substrate.core.journal.AbstractJournalSpi;
import org.jwcarman.substrate.core.journal.JournalIdOrder;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.journal.JournalAlreadyExistsException;
import org.jwcarman.substrate.journal.JournalCompletedException;
import org.jwcarman.substrate.journal.JournalExpiredException;

/**
 * In-process {@link org.jwcarman.substrate.core.journal.JournalSpi} fallback, and the reference
 * implementation of the journal contract. State dies with the JVM.
 *
 * <p>Whatever happens to one journal happens in the map's {@code compute}, so one thing at a time.
 */
public class InMemoryJournalSpi extends AbstractJournalSpi {

  private static final int DEFAULT_MAX_LEN = 100_000;

  /**
   * One journal.
   *
   * @param deadline when it expires, or {@link Instant#MAX} if it doesn't
   */
  private record Stored(
      String token,
      Duration inactivityTtl,
      Instant deadline,
      boolean completed,
      BoundedEntryList entries) {

    boolean isDead(Instant now) {
      return !now.isBefore(deadline);
    }

    boolean isLive(JournalRef journal, Instant now) {
      return token.equals(journal.token()) && !isDead(now);
    }

    Stored appendedTo(Instant now) {
      return new Stored(token, inactivityTtl, now.plus(inactivityTtl), false, entries);
    }

    Stored completed(Instant retainedUntil) {
      return new Stored(token, inactivityTtl, retainedUntil, true, entries);
    }
  }

  private final ConcurrentMap<String, Stored> store = new ConcurrentHashMap<>();
  private final int maxLen;

  /** Shared by all journals, so that IDs go on when a name is used again. */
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
    String token = UUID.randomUUID().toString();
    store.compute(
        key,
        (_, current) -> {
          Instant now = Instant.now();
          if (current != null && !current.isDead(now)) {
            throw new JournalAlreadyExistsException(key);
          }
          return new Stored(
              token, inactivityTtl, now.plus(inactivityTtl), false, new BoundedEntryList(maxLen));
        });
    return new JournalRef(key, token);
  }

  @Override
  public Optional<JournalRef> find(String key) {
    Instant now = Instant.now();
    return Optional.ofNullable(store.get(key))
        .filter(stored -> !stored.isDead(now))
        .map(stored -> new JournalRef(key, stored.token()));
  }

  @Override
  public String append(JournalRef journal, byte[] data, Duration entryTtl) {
    AtomicReference<String> id = new AtomicReference<>();
    change(
        journal,
        (stored, now) -> {
          if (stored.completed()) {
            throw new JournalCompletedException(journal.key());
          }
          id.set(counter.incrementAndGet() + "-0");
          stored
              .entries()
              .add(new RawJournalEntry(id.get(), journal.key(), data, now), endOf(entryTtl, now));
          return stored.appendedTo(now);
        });
    return id.get();
  }

  @Override
  public Comparator<String> idOrder() {
    return JournalIdOrder.byNumberAndSequence();
  }

  @Override
  public List<RawJournalEntry> readAfter(JournalRef journal, String afterId) {
    long cursor = parseId(afterId);
    return liveEntries(journal).stream().filter(entry -> parseId(entry.id()) > cursor).toList();
  }

  @Override
  public List<RawJournalEntry> readLast(JournalRef journal, int count) {
    List<RawJournalEntry> live = liveEntries(journal);
    return List.copyOf(live.subList(Math.max(0, live.size() - count), live.size()));
  }

  @Override
  public void complete(JournalRef journal, Duration retentionTtl) {
    change(journal, (stored, now) -> stored.completed(endOf(retentionTtl, now)));
  }

  @Override
  public boolean isComplete(JournalRef journal) {
    return live(journal, Instant.now()).completed();
  }

  @Override
  public boolean delete(JournalRef journal) {
    return removeIf(journal.key(), stored -> stored.token().equals(journal.token()));
  }

  @Override
  public int sweep(int maxToSweep) {
    Instant now = Instant.now();
    int removed = 0;
    var keys = store.keySet().iterator();
    while (keys.hasNext() && removed < maxToSweep) {
      // Looked at again in its turn: the name may have been used again since.
      if (removeIf(keys.next(), stored -> stored.isDead(now))) {
        removed++;
      }
    }
    return removed;
  }

  /** Replaces a live journal by what the change makes of it. */
  private void change(JournalRef journal, BiFunction<Stored, Instant, Stored> change) {
    store.compute(
        journal.key(),
        (_, stored) -> {
          Instant now = Instant.now();
          return change.apply(requireLive(journal, stored, now), now);
        });
  }

  private boolean removeIf(String key, Predicate<Stored> condition) {
    AtomicBoolean removed = new AtomicBoolean();
    store.computeIfPresent(
        key,
        (_, stored) -> {
          removed.set(condition.test(stored));
          return removed.get() ? null : stored;
        });
    return removed.get();
  }

  private List<RawJournalEntry> liveEntries(JournalRef journal) {
    Instant now = Instant.now();
    return live(journal, now).entries().snapshot().stream()
        .filter(entry -> entry.expiresAt().isAfter(now))
        .map(TimedEntry::entry)
        .toList();
  }

  private Stored live(JournalRef journal, Instant now) {
    return requireLive(journal, store.get(journal.key()), now);
  }

  private static Stored requireLive(JournalRef journal, Stored stored, Instant now) {
    if (stored == null || !stored.isLive(journal, now)) {
      throw new JournalExpiredException(journal.key());
    }
    return stored;
  }

  /** When a TTL that begins now runs out. {@code Duration.ZERO} means that there is none. */
  private static Instant endOf(Duration ttl, Instant now) {
    return ttl.isZero() ? Instant.MAX : now.plus(ttl);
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
