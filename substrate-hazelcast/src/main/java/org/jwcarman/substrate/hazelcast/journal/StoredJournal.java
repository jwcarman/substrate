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

import java.io.Serializable;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * A journal as Hazelcast holds it: its record and its entries. It never changes. A write makes a
 * new one, which shares the entries, so that Hazelcast can copy a journal at any time.
 *
 * <p>All times are in milliseconds, by the clock of the member that owns the journal.
 */
final class StoredJournal implements Serializable {

  private static final long serialVersionUID = 1L;

  private static final int CHUNK = 256;

  private static final long NEVER = Long.MAX_VALUE;

  /** Longer TTLs are as good as this one, and would only overflow. */
  private static final Duration LONGEST = Duration.ofDays(36_500);

  /** Room for that many IDs in each millisecond, so that a later journal's IDs are higher. */
  private static final long IDS_PER_MILLI = 1_000_000;

  /** Hazelcast counts in whole seconds, and can be early by one. */
  private static final long SPARE_SECONDS = 2;

  /** How long the last ID of a deleted journal is known, for the next one with its name. */
  private static final Duration DELETED_FOR = Duration.ofMinutes(1);

  /** Hazelcast gives up sending an append again long before that. */
  private static final long WRITER_KNOWN_FOR = Duration.ofMinutes(5).toMillis();

  private enum State {
    OPEN,
    COMPLETED,
    DELETED
  }

  /** Some entries, and from when on none of them is read any more. */
  private static final class Chunk implements Serializable {

    private static final long serialVersionUID = 1L;

    private static final Chunk EMPTY = new Chunk(new StoredEntry[0], 0);

    private final StoredEntry[] entries;
    private final long expires;

    Chunk(StoredEntry[] entries, long expires) {
      this.entries = entries;
      this.expires = expires;
    }

    StoredEntry[] entries() {
      return entries;
    }

    long expires() {
      return expires;
    }

    Chunk with(StoredEntry entry) {
      StoredEntry[] more = Arrays.copyOf(entries, entries.length + 1);
      more[entries.length] = entry;
      return new Chunk(more, Math.max(expires, entry.expires()));
    }

    boolean isFull() {
      return entries.length == CHUNK;
    }

    long lastId() {
      return entries[entries.length - 1].id();
    }
  }

  /** The last append of a writer, the ID that its entry got, and when. */
  private record LastAppend(AppendId append, long id, long time) implements Serializable {

    private static final long serialVersionUID = 1L;
  }

  private static final LastAppend[] NO_APPENDS = {};

  private final long start;
  private final long last;
  private final long request;
  private final Duration inactivity;
  private final long deadline;
  private final State state;
  private final LastAppend[] appends;
  private final Chunk[] chunks;

  private StoredJournal(
      long start,
      long last,
      long request,
      Duration inactivity,
      long deadline,
      State state,
      LastAppend[] appends,
      Chunk... chunks) {
    this.start = start;
    this.last = last;
    this.request = request;
    this.inactivity = inactivity;
    this.deadline = deadline;
    this.state = state;
    this.appends = appends;
    this.chunks = chunks;
  }

  /**
   * A new journal.
   *
   * @param request tells this creation from all others
   * @param before the journal that had the name before, if Hazelcast still knows it
   */
  static StoredJournal created(
      long request, Duration inactivity, long now, Optional<StoredJournal> before) {
    long start = Math.max(now * IDS_PER_MILLI, before.map(journal -> journal.last + 1).orElse(0L));
    return new StoredJournal(
        start, start, request, inactivity, endOf(inactivity, now), State.OPEN, NO_APPENDS);
  }

  /** With one more entry, and without what has expired or is too much. */
  StoredJournal withEntry(AppendId append, byte[] data, Duration ttl, long now, int maxEntries) {
    long id = last + 1;
    StoredEntry entry = new StoredEntry(id, now, endOf(ttl, now), data);
    List<Chunk> kept = new ArrayList<>(chunks.length + 1);
    for (Chunk chunk : chunks) {
      if (now < chunk.expires()) {
        kept.add(chunk);
      }
    }
    if (kept.isEmpty() || kept.getLast().isFull()) {
      kept.add(Chunk.EMPTY);
    }
    kept.set(kept.size() - 1, kept.getLast().with(entry));
    int size = kept.stream().mapToInt(chunk -> chunk.entries().length).sum();
    int excess = 0;
    while (size - kept.get(excess).entries().length >= maxEntries) {
      size -= kept.get(excess).entries().length;
      excess++;
    }
    return new StoredJournal(
        start,
        id,
        request,
        inactivity,
        endOf(inactivity, now),
        State.OPEN,
        appendsWith(new LastAppend(append, id, now)),
        kept.subList(excess, kept.size()).toArray(Chunk[]::new));
  }

  /** In place of the writer's append before, and without writers that have long been quiet. */
  private LastAppend[] appendsWith(LastAppend latest) {
    List<LastAppend> known = new ArrayList<>(appends.length + 1);
    for (LastAppend other : appends) {
      if (other.append().writer() != latest.append().writer()
          && latest.time() - other.time() < WRITER_KNOWN_FOR) {
        known.add(other);
      }
    }
    known.add(latest);
    return known.toArray(LastAppend[]::new);
  }

  StoredJournal completed(Duration retention, long now) {
    return new StoredJournal(
        start, last, request, inactivity, endOf(retention, now), State.COMPLETED, appends, chunks);
  }

  /**
   * What is left of a deleted journal: its last ID.
   *
   * @param deleteRequest tells this deletion from all others
   */
  StoredJournal deleted(long deleteRequest, long now) {
    return new StoredJournal(
        start, last, deleteRequest, inactivity, endOf(DELETED_FOR, now), State.DELETED, NO_APPENDS);
  }

  /** Before its first ID, and different for each journal with its name. */
  long start() {
    return start;
  }

  /** The last ID it gave out, or its start. */
  long last() {
    return last;
  }

  /** What created it or, if it is deleted, what deleted it. */
  long request() {
    return request;
  }

  boolean isLive(long now) {
    return state != State.DELETED && now < deadline;
  }

  boolean isCompleted() {
    return state == State.COMPLETED;
  }

  /** How many entries it holds, with expired ones. */
  int size() {
    return Arrays.stream(chunks).mapToInt(chunk -> chunk.entries().length).sum();
  }

  /** The ID that an append got, if it is its writer's last one. */
  OptionalLong idOf(AppendId append) {
    for (LastAppend known : appends) {
      if (known.append().equals(append)) {
        return OptionalLong.of(known.id());
      }
    }
    return OptionalLong.empty();
  }

  /**
   * The oldest readable entries after a position.
   *
   * @param atMost how many entries to return at most
   * @param atMostBytes how much they may hold together, unless it is only one
   */
  List<StoredEntry> after(long id, long now, int atMost, long atMostBytes) {
    Page page = new Page(atMost, atMostBytes);
    for (int c = firstChunkAfter(id); c < chunks.length && page.hasRoom(); c++) {
      if (now < chunks[c].expires()) {
        for (StoredEntry entry : chunks[c].entries()) {
          if (entry.id() > id && entry.isReadable(now)) {
            page.add(entry);
          }
        }
      }
    }
    return page.entries;
  }

  /** The newest readable entries before a position, oldest first. */
  List<StoredEntry> before(long id, long now, int atMost, long atMostBytes) {
    Page page = new Page(atMost, atMostBytes);
    for (int c = chunks.length - 1; c >= 0 && page.hasRoom(); c--) {
      StoredEntry[] entries = chunks[c].entries();
      if (now < chunks[c].expires() && entries[0].id() < id) {
        for (int e = entries.length - 1; e >= 0; e--) {
          if (entries[e].id() < id && entries[e].isReadable(now)) {
            page.add(entries[e]);
          }
        }
      }
    }
    Collections.reverse(page.entries);
    return page.entries;
  }

  private int firstChunkAfter(long id) {
    int from = 0;
    int to = chunks.length;
    while (from < to) {
      int middle = (from + to) >>> 1;
      if (chunks[middle].lastId() <= id) {
        from = middle + 1;
      } else {
        to = middle;
      }
    }
    return from;
  }

  /** The TTL to give Hazelcast, in whole seconds, or zero for none. */
  Duration keepFor(long now) {
    if (state == State.DELETED) {
      return DELETED_FOR;
    }
    if (deadline == NEVER) {
      return Duration.ZERO;
    }
    long seconds = Math.ceilDiv(Math.max(0, deadline - now), 1_000) + SPARE_SECONDS;
    return seconds > Integer.MAX_VALUE ? Duration.ZERO : Duration.ofSeconds(seconds);
  }

  private static long endOf(Duration ttl, long now) {
    if (ttl.isZero()) {
      return NEVER;
    }
    Duration atMost = ttl.compareTo(LONGEST) > 0 ? LONGEST : ttl;
    return now + Math.max(1, atMost.toMillis());
  }

  /** Collects entries until it is full, and takes the first one whatever its size. */
  private static final class Page {
    private final List<StoredEntry> entries = new ArrayList<>();
    private final int atMost;
    private final long atMostBytes;
    private long bytes;
    private boolean full;

    Page(int atMost, long atMostBytes) {
      this.atMost = atMost;
      this.atMostBytes = atMostBytes;
    }

    boolean hasRoom() {
      return !full;
    }

    void add(StoredEntry entry) {
      bytes += entry.data().length;
      full = full || entries.size() == atMost || (!entries.isEmpty() && bytes > atMostBytes);
      if (!full) {
        entries.add(entry);
      }
    }
  }
}
