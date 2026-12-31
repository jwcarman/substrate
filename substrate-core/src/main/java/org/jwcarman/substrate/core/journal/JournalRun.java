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
package org.jwcarman.substrate.core.journal;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The newest entries of a journal, for the subscribers that share a reader: the position it starts
 * at, and what was read after that. A {@code null} position is the beginning of the journal. Times
 * are values of {@link System#nanoTime()}. Not safe for use by several threads at once.
 */
final class JournalRun {

  private record Held(RawJournalEntry entry, long addedAtNanos) {}

  private final Deque<Held> entries = new ArrayDeque<>();
  private final Comparator<String> order;
  private final long keepForNanos;
  private final long maxBytes;
  private String start;
  private long bytes;

  /**
   * @param order the backend's order of IDs, or {@code null} if it has none to offer
   */
  JournalRun(String start, Comparator<String> order, Duration keepFor, long maxBytes) {
    this.start = start;
    this.order = order;
    this.keepForNanos = keepFor.toNanos();
    this.maxBytes = maxBytes;
  }

  /** Where the run ends: the ID to read after next. */
  String position() {
    return entries.isEmpty() ? start : entries.getLast().entry().id();
  }

  /** The ID of the newest entry held, if there is one. */
  Optional<String> newest() {
    return entries.isEmpty() ? Optional.empty() : Optional.of(position());
  }

  /**
   * Moves the start back to an earlier position, so that whoever is there can follow the run too.
   * Only an empty run can do that, and only if the backend told the order of its IDs.
   *
   * @return whether the start moved
   */
  boolean startEarlier(String id) {
    boolean earlier =
        entries.isEmpty()
            && order != null
            && start != null
            && (id == null || order.compare(id, start) < 0);
    if (earlier) {
      start = id;
    }
    return earlier;
  }

  void add(List<RawJournalEntry> added, long nowNanos) {
    for (RawJournalEntry entry : added) {
      entries.addLast(new Held(entry, nowNanos));
      bytes += entry.data().length;
    }
    while (bytes > maxBytes && entries.size() > 1) {
      dropOldest();
    }
  }

  /** Drops the entries that have been held for long enough. */
  void trim(long nowNanos) {
    while (!entries.isEmpty() && nowNanos - entries.getFirst().addedAtNanos() >= keepForNanos) {
      dropOldest();
    }
  }

  /** How long until {@link #trim} has something to drop, or empty if nothing is held. */
  OptionalLong nanosUntilTrim(long nowNanos) {
    if (entries.isEmpty()) {
      return OptionalLong.empty();
    }
    long age = nowNanos - entries.getFirst().addedAtNanos();
    return OptionalLong.of(Math.max(0, keepForNanos - age));
  }

  /**
   * Returns what comes after the given position, or empty if the run can't tell, because the
   * position is before its start or can't be compared.
   */
  Optional<List<RawJournalEntry>> after(String id) {
    // From the newest back: nearly every subscriber is at the end or close to it.
    List<RawJournalEntry> found = new ArrayList<>();
    Iterator<Held> newestFirst = entries.descendingIterator();
    while (newestFirst.hasNext()) {
      RawJournalEntry entry = newestFirst.next().entry();
      if (isAtOrBefore(entry.id(), id)) {
        return Optional.of(oldestFirst(found));
      }
      found.add(entry);
    }
    return Objects.equals(start, id) || (id != null && startsAtOrBefore(id))
        ? Optional.of(oldestFirst(found))
        : Optional.empty();
  }

  private boolean startsAtOrBefore(String id) {
    return order != null && (start == null || order.compare(start, id) <= 0);
  }

  private boolean isAtOrBefore(String entryId, String id) {
    return entryId.equals(id) || (id != null && order != null && order.compare(entryId, id) <= 0);
  }

  private static List<RawJournalEntry> oldestFirst(List<RawJournalEntry> newestFirst) {
    Collections.reverse(newestFirst);
    return newestFirst;
  }

  private void dropOldest() {
    RawJournalEntry dropped = entries.removeFirst().entry();
    start = dropped.id();
    bytes -= dropped.data().length;
  }
}
