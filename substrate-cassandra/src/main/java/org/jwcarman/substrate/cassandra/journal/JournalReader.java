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
package org.jwcarman.substrate.cassandra.journal;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * Reads entries. The state comes first: it tells whether the journal lives and where it ends. Every
 * entry up to there was stored before, so none can turn up later.
 */
final class JournalReader {

  private static final int MOST_ENTRIES = 1_000;
  private static final int MOST_BYTES = 1_000_000;

  private final JournalTables tables;

  JournalReader(JournalTables tables) {
    this.tables = tables;
  }

  /** Reads the state of the journal that has a key now, if it lives. */
  Optional<JournalState> find(String key) {
    return Optional.of(tables.read(key)).filter(JournalState::isLive);
  }

  /** Reads a journal's state, if it lives. */
  Optional<JournalState> live(String key, long journal) {
    return find(key).filter(state -> state.isOf(journal));
  }

  /** Reads the first entries after an ID, or nothing if the journal is gone. */
  Optional<List<JournalEntry>> after(String key, long journal, long after) {
    return read(key, journal, after, true, MOST_ENTRIES, MOST_BYTES);
  }

  /** Reads the last entries, oldest first, or nothing if the journal is gone. */
  Optional<List<JournalEntry>> last(String key, long journal, int count) {
    Optional<List<JournalEntry>> entries = read(key, journal, 0, false, count, Long.MAX_VALUE);
    entries.ifPresent(Collections::reverse);
    return entries;
  }

  private Optional<List<JournalEntry>> read(
      String key, long journal, long after, boolean up, int mostEntries, long mostBytes) {
    Optional<JournalState> state = live(key, journal);
    if (state.isEmpty()) {
      return Optional.empty();
    }
    long first = Math.max(after, state.get().before());
    long last = state.get().last();
    List<JournalEntry> entries = new ArrayList<>();
    if (first >= last || mostEntries == 0) {
      return Optional.of(entries);
    }
    long bytes = 0;
    int part = Math.clamp(MOST_BYTES / (state.get().largest() + 1L), 1, MOST_ENTRIES);
    for (JournalEntry entry : tables.entries(key, first, last, up, Math.min(part, mostEntries))) {
      if (!JournalTimes.hasPassed(entry.expires())) {
        entries.add(entry);
        bytes += entry.size();
        if (entries.size() == mostEntries || bytes >= mostBytes) {
          break;
        }
      }
    }
    // They may all have expired, or the journal has been deleted since.
    return entries.isEmpty() && live(key, journal).isEmpty()
        ? Optional.empty()
        : Optional.of(entries);
  }
}
