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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;
import org.jwcarman.substrate.core.journal.JournalReader.Member;
import org.jwcarman.substrate.core.notifier.Notifier;
import org.jwcarman.substrate.core.subscription.Handoff;

/**
 * The readers of the journals that have subscribers on this node: one for each journal, however
 * many subscribers it has. A reader starts with the first subscriber and ends with the last.
 */
public final class JournalReaders {

  /** How long a backend's reads may keep failing before subscribers are told, by default. */
  public static final Duration DEFAULT_ERROR_AFTER = Duration.ofSeconds(30);

  private final ConcurrentMap<String, JournalReader> readers = new ConcurrentHashMap<>();
  private final JournalSpi spi;
  private final Notifier notifier;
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
    this.spi = spi;
    this.notifier = notifier;
    this.timings = timings;
  }

  ReaderTimings timings() {
    return timings;
  }

  /** Joins the reader of the key, starting one if there is none. */
  Member join(String key, Handoff<?> handoff) {
    AtomicReference<Member> joined = new AtomicReference<>();
    readers.compute(
        key,
        (_, current) -> {
          if (current != null && current.tryAdd(handoff, joined)) {
            return current;
          }
          JournalReader created = new JournalReader(key, spi, notifier, timings, this);
          created.tryAdd(handoff, joined);
          return created;
        });
    Member member = joined.get();
    // Outside compute: starting subscribes to the notifier, which may take a while.
    member.reader().start();
    return member;
  }

  /** The ID of the newest entry held for the key, if there is one. */
  Optional<String> newest(String key) {
    return Optional.ofNullable(readers.get(key)).flatMap(JournalReader::newest);
  }

  void remove(String key, JournalReader reader) {
    readers.remove(key, reader);
  }

  /** How many journals have a reader. */
  int size() {
    return readers.size();
  }
}
