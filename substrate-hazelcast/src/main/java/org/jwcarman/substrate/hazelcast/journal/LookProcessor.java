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

import com.hazelcast.core.ReadOnly;
import com.hazelcast.map.EntryProcessor;
import java.util.Map;

/** Tells the start of the live journal with a name, and whether it is completed. */
final class LookProcessor extends JournalProcessor<JournalProcessor.Outcome> implements ReadOnly {

  private static final long serialVersionUID = 1L;

  @Override
  Outcome process(Map.Entry<String, StoredJournal> entry, long now) {
    StoredJournal journal = entry.getValue();
    if (journal == null || !journal.isLive(now)) {
      return Outcome.failed(Status.GONE);
    }
    return new Outcome(journal.isCompleted() ? Status.COMPLETED : Status.DONE, journal.start());
  }

  @Override
  public EntryProcessor<String, StoredJournal, Outcome> getBackupProcessor() {
    return null;
  }
}
