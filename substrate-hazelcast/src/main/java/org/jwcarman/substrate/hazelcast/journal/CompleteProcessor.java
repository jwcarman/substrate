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

/** Completes a journal, or gives a completed one another retention. */
final class CompleteProcessor extends JournalProcessor<JournalProcessor.Outcome> {

  private static final long serialVersionUID = 1L;

  private final long start;
  private final Duration retention;

  CompleteProcessor(long start, Duration retention) {
    this.start = start;
    this.retention = retention;
  }

  @Override
  Outcome process(Map.Entry<String, StoredJournal> entry, long now) {
    StoredJournal journal = entry.getValue();
    if (!isLive(journal, start, now)) {
      return Outcome.failed(Status.GONE);
    }
    store(entry, journal.completed(retention, now), now);
    return Outcome.done(start);
  }
}
