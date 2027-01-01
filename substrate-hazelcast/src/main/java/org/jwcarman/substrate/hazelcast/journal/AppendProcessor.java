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

import java.time.Duration;
import java.util.Map;
import java.util.OptionalLong;

/** Appends an entry, and returns its ID. */
final class AppendProcessor extends JournalProcessor<JournalProcessor.Outcome> {

  private static final long serialVersionUID = 1L;

  private final long start;
  private final AppendId append;
  private final byte[] data;
  private final Duration ttl;
  private final int maxEntries;

  AppendProcessor(long start, AppendId append, byte[] data, Duration ttl, int maxEntries) {
    this.start = start;
    this.append = append;
    this.data = data;
    this.ttl = ttl;
    this.maxEntries = maxEntries;
  }

  @Override
  Outcome process(Map.Entry<String, StoredJournal> entry, long now) {
    StoredJournal journal = entry.getValue();
    if (!isLive(journal, start, now)) {
      return Outcome.failed(Status.GONE);
    }
    OptionalLong done = journal.idOf(append);
    if (done.isPresent()) {
      return Outcome.done(done.getAsLong());
    }
    if (journal.isCompleted()) {
      return Outcome.failed(Status.COMPLETED);
    }
    StoredJournal longer = journal.withEntry(append, data, ttl, now, maxEntries);
    store(entry, longer, now);
    return Outcome.done(longer.last());
  }
}
