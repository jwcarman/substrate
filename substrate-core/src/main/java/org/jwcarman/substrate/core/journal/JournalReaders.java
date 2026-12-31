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
import java.util.Optional;
import org.jwcarman.substrate.core.journal.JournalReader.Member;
import org.jwcarman.substrate.core.notifier.Notifier;
import org.jwcarman.substrate.core.subscription.Handoff;
import org.jwcarman.substrate.core.subscription.ReaderTimings;
import org.jwcarman.substrate.core.subscription.SharedReaders;

/**
 * The readers of the journals that have subscribers on this node: one for each journal, however
 * many subscribers it has. A reader starts with the first subscriber and ends with the last.
 */
public final class JournalReaders {

  private final SharedReaders<Member, JournalReader> readers;
  private final ReaderTimings timings;

  /**
   * Creates a registry without any readers.
   *
   * @param spi the backend to read
   * @param notifier announces changes to the readers
   * @param pollInterval how long an idle reader waits before it reads without having been notified
   * @param errorAfter how long reads may keep failing before subscribers end with an error; zero
   *     ends them at the first failure
   */
  public JournalReaders(
      JournalSpi spi, Notifier notifier, Duration pollInterval, Duration errorAfter) {
    this(spi, notifier, ReaderTimings.of(pollInterval, errorAfter));
  }

  JournalReaders(JournalSpi spi, Notifier notifier, ReaderTimings timings) {
    this.timings = timings;
    this.readers =
        new SharedReaders<>(
            (key, registry) -> new JournalReader(key, spi, notifier, timings, registry));
  }

  ReaderTimings timings() {
    return timings;
  }

  /** Joins the reader of the key, starting one if there is none. */
  Member join(String key, Handoff<?> handoff) {
    return readers.join(key, reader -> reader.newMember(handoff));
  }

  /** The ID of the newest entry held for the key, if there is one. */
  Optional<String> newest(String key) {
    return readers.find(key).flatMap(JournalReader::newest);
  }

  /** How many journals have a reader. */
  int size() {
    return readers.size();
  }
}
