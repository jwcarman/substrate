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

import com.datastax.oss.driver.api.core.DriverException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import org.jwcarman.substrate.cassandra.journal.JournalState.Kind;
import org.jwcarman.substrate.cassandra.journal.JournalTables.Listed;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Removes what Cassandra can't remove itself, which is what has no TTL. The journals that have such
 * rows are on a list. Each sweep looks at the next part of it, so that journals that live long
 * don't keep it from the others.
 */
final class JournalSweep {

  private static final Logger log = LoggerFactory.getLogger(JournalSweep.class);

  /** What is younger may belong to a journal that is being created. */
  private static final Duration YOUNG = Duration.ofMinutes(1);

  private static final int MOST_FAILURES = 3;
  private static final Listed BEFORE_ALL = new Listed("", Long.MIN_VALUE);

  private final JournalTables tables;
  private final JournalWriter writer;

  private int shard = ThreadLocalRandom.current().nextInt(JournalTables.SHARDS);
  private Listed position = BEFORE_ALL;
  private int failures;

  JournalSweep(JournalTables tables, JournalWriter writer) {
    this.tables = tables;
    this.writer = writer;
  }

  /** Looks at so many journals, and returns how many it has removed. */
  synchronized int sweep(int most) {
    int looked = 0;
    int removed = 0;
    int shards = 0;
    failures = 0;
    while (looked < most && shards < JournalTables.SHARDS) {
      List<Listed> next = tables.listed(shard, position, most - looked);
      for (Listed journal : next) {
        position = journal;
        looked++;
        removed += tryRemove(journal) ? 1 : 0;
      }
      if (looked < most) {
        shard = (shard + 1) % JournalTables.SHARDS;
        position = BEFORE_ALL;
        shards++;
      }
    }
    return removed;
  }

  private boolean tryRemove(Listed journal) {
    try {
      boolean removed = remove(journal);
      failures = 0;
      return removed;
    } catch (DriverException e) {
      failures++;
      if (failures == MOST_FAILURES) {
        throw e;
      }
      log.warn(
          "Removing what is left of journal '{}' failed; it is tried again later",
          journal.key(),
          e);
      return false;
    }
  }

  private boolean remove(Listed journal) {
    JournalState state = tables.read(journal.key());
    if (state.isOf(journal.start())) {
      if (state.isLive()) {
        return false;
      }
      if (state.kind() != Kind.GONE
          && writer
              .change(
                  journal.key(),
                  old -> old.isOf(journal.start()) && old.kind() != Kind.GONE && !old.isLive(),
                  old -> JournalChange.to(old.thenGone()))
              .isEmpty()) {
        return false; // Somebody else was faster, maybe with a new journal. The next sweep looks.
      }
    } else if (state.start() > journal.start()) {
      tables.removeEntries(journal.key(), journal.start(), state.start() - 1);
    } else {
      long old = (System.currentTimeMillis() - YOUNG.toMillis()) * JournalState.IDS_PER_MILLI;
      if (journal.start() > old) {
        return false; // It is listed just before it is created.
      }
      tables.removeEntries(journal.key(), journal.start(), old);
    }
    tables.unlist(journal);
    return true;
  }
}
