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
import java.util.List;
import java.util.Map;

/**
 * Reads some entries of a journal. It takes only so many that the member can soon go on with other
 * work.
 */
final class ReadProcessor extends JournalProcessor<JournalProcessor.Page> implements ReadOnly {

  private static final long serialVersionUID = 1L;

  private static final int PAGE = 1_000;
  private static final long PAGE_BYTES = 1_000_000;

  private final long start;
  private final long position;
  private final int count;
  private final boolean forwards;

  private ReadProcessor(long start, long position, int count, boolean forwards) {
    this.start = start;
    this.position = position;
    this.count = count;
    this.forwards = forwards;
  }

  static ReadProcessor after(long start, long position) {
    return new ReadProcessor(start, position, PAGE, true);
  }

  static ReadProcessor before(long start, long position, int count) {
    return new ReadProcessor(start, position, Math.clamp(count, 0, PAGE), false);
  }

  @Override
  Page process(Map.Entry<String, StoredJournal> entry, long now) {
    StoredJournal journal = entry.getValue();
    if (!isLive(journal, start, now)) {
      return new Page(Status.GONE, List.of());
    }
    return new Page(
        Status.DONE,
        forwards
            ? journal.after(position, now, count, PAGE_BYTES)
            : journal.before(position, now, count, PAGE_BYTES));
  }

  @Override
  public EntryProcessor<String, StoredJournal, Page> getBackupProcessor() {
    return null;
  }
}
