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

import java.util.Map;

/** Deletes a journal, and returns whether there was one. */
final class DeleteProcessor extends JournalProcessor<Boolean> {

  private static final long serialVersionUID = 1L;

  private final long start;
  private final long request;

  DeleteProcessor(long start, long request) {
    this.start = start;
    this.request = request;
  }

  @Override
  Boolean process(Map.Entry<String, StoredJournal> entry, long now) {
    StoredJournal journal = entry.getValue();
    if (!isLive(journal, start, now)) {
      return journal != null && journal.request() == request;
    }
    store(entry, journal.deleted(request, now), now);
    return true;
  }
}
