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

import com.hazelcast.map.EntryProcessor;
import com.hazelcast.map.ExtendedMapEntry;
import java.io.Serializable;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Something done to one journal. Hazelcast runs it on the member that owns the journal, and nothing
 * else on that journal meanwhile, and then on the members with a backup. If a member dies,
 * Hazelcast may run it again, so a write has to find out that it is done already.
 *
 * @param <R> what it returns
 */
abstract class JournalProcessor<R> implements EntryProcessor<String, StoredJournal, R> {

  private static final long serialVersionUID = 1L;

  /** How it went. */
  enum Status {
    DONE,
    TAKEN,
    COMPLETED,
    GONE
  }

  /**
   * An answer with a position.
   *
   * @param status how it went
   * @param value the position, or 0 if there is none
   */
  record Outcome(Status status, long value) implements Serializable {

    private static final long serialVersionUID = 1L;

    static Outcome done(long value) {
      return new Outcome(Status.DONE, value);
    }

    static Outcome failed(Status status) {
      return new Outcome(status, 0);
    }
  }

  /**
   * An answer with entries.
   *
   * @param status how it went
   * @param entries the entries
   */
  record Page(Status status, List<StoredEntry> entries) implements Serializable {

    private static final long serialVersionUID = 1L;
  }

  /** By the clock of the owner. The backups get it too, and so store the same. */
  private long now;

  @Override
  public final R process(Map.Entry<String, StoredJournal> entry) {
    if (now == 0) {
      now = System.currentTimeMillis();
    }
    return process(entry, now);
  }

  abstract R process(Map.Entry<String, StoredJournal> entry, long time);

  static boolean isLive(StoredJournal journal, long start, long now) {
    return journal != null && journal.start() == start && journal.isLive(now);
  }

  static void store(Map.Entry<String, StoredJournal> entry, StoredJournal journal, long now) {
    if (!(entry instanceof ExtendedMapEntry<String, StoredJournal> extended)) {
      throw new IllegalStateException(
          "Hazelcast entry does not support per-entry TTL: " + entry.getClass());
    }
    extended.setValue(journal, journal.keepFor(now).toSeconds(), TimeUnit.SECONDS);
  }
}
