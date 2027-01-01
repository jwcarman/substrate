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
import java.util.Optional;

/** Creates a journal, and returns its start, unless a live one has the name. */
final class CreateProcessor extends JournalProcessor<JournalProcessor.Outcome> {

  private static final long serialVersionUID = 1L;

  private final long request;
  private final Duration inactivity;

  CreateProcessor(long request, Duration inactivity) {
    this.request = request;
    this.inactivity = inactivity;
  }

  @Override
  Outcome process(Map.Entry<String, StoredJournal> entry, long now) {
    Optional<StoredJournal> before = Optional.ofNullable(entry.getValue());
    Optional<StoredJournal> live = before.filter(journal -> journal.isLive(now));
    if (live.isPresent()) {
      return live.filter(journal -> journal.request() == request)
          .map(journal -> Outcome.done(journal.start()))
          .orElseGet(() -> Outcome.failed(Status.TAKEN));
    }
    StoredJournal created = StoredJournal.created(request, inactivity, now, before);
    store(entry, created, now);
    return Outcome.done(created.start());
  }
}
