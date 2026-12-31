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

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.hazelcast.AbstractHazelcastIT;
import tools.jackson.databind.ObjectMapper;

class HazelcastJournalSpiIT extends AbstractHazelcastIT {

  private HazelcastJournalSpi journal;
  private final ObjectMapper objectMapper = new ObjectMapper();

  @BeforeEach
  void setUp() {
    journal = new HazelcastJournalSpi(hazelcast, objectMapper, "substrate:journal:", 1000);
  }

  @Test
  void existsReturnsFalseForNeverCreatedKey() {
    assertThat(journal.exists(journal.journalKey("never-" + System.nanoTime()))).isFalse();
  }

  @Test
  void existsReturnsTrueAfterAppend() {
    String key = journal.journalKey("exists-" + System.nanoTime());
    journal.append(key, "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    assertThat(journal.exists(key)).isTrue();
  }

  @Test
  void appendReturnsSequenceId() {
    String key = journal.journalKey("append-test-" + System.nanoTime());
    String id = journal.append(key, "hello".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    assertThat(id).matches("\\d+");
  }

  @Test
  void appendReturnsMonotonicallyIncreasingIds() {
    String key = journal.journalKey("mono-" + System.nanoTime());
    String id1 = journal.append(key, "first".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    String id2 =
        journal.append(key, "second".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    assertThat(Long.parseLong(id2)).isGreaterThan(Long.parseLong(id1));
  }

  @Test
  void readAfterReturnsEntriesInOrder() {
    String key = journal.journalKey("read-after-" + System.nanoTime());
    String id1 =
        journal.append(key, "payload1".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    String id2 =
        journal.append(key, "payload2".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    String id3 =
        journal.append(key, "payload3".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    List<RawJournalEntry> entries = journal.readAfter(key, id1);

    assertThat(entries).hasSize(2);
    assertThat(entries.get(0).id()).isEqualTo(id2);
    assertThat(new String(entries.get(0).data(), StandardCharsets.UTF_8)).isEqualTo("payload2");
    assertThat(entries.get(1).id()).isEqualTo(id3);
    assertThat(new String(entries.get(1).data(), StandardCharsets.UTF_8)).isEqualTo("payload3");
  }

  @Test
  void readAfterReturnsEmptyForUnknownKey() {
    String key = journal.journalKey("nonexistent-" + System.nanoTime());
    List<RawJournalEntry> entries = journal.readAfter(key, "0");
    assertThat(entries).isEmpty();
  }

  @Test
  void readLastReturnsLastNInChronologicalOrder() {
    String key = journal.journalKey("read-last-" + System.nanoTime());
    journal.append(key, "first".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.append(key, "second".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.append(key, "third".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.append(key, "fourth".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    List<RawJournalEntry> entries = journal.readLast(key, 2);

    assertThat(entries).hasSize(2);
    assertThat(new String(entries.get(0).data(), StandardCharsets.UTF_8)).isEqualTo("third");
    assertThat(new String(entries.get(1).data(), StandardCharsets.UTF_8)).isEqualTo("fourth");
  }

  @Test
  void readLastReturnsEmptyForUnknownKey() {
    String key = journal.journalKey("nonexistent-" + System.nanoTime());
    List<RawJournalEntry> entries = journal.readLast(key, 5);
    assertThat(entries).isEmpty();
  }

  @Test
  void readLastReturnsAllWhenCountExceedsSize() {
    String key = journal.journalKey("small-" + System.nanoTime());
    journal.append(key, "one".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.append(key, "two".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    List<RawJournalEntry> entries = journal.readLast(key, 100);

    assertThat(entries).hasSize(2);
    assertThat(new String(entries.get(0).data(), StandardCharsets.UTF_8)).isEqualTo("one");
    assertThat(new String(entries.get(1).data(), StandardCharsets.UTF_8)).isEqualTo("two");
  }

  @Test
  void deleteDestroysRingbuffer() {
    String key = journal.journalKey("delete-" + System.nanoTime());
    journal.append(key, "hello".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.append(key, "world".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    journal.delete(key);

    List<RawJournalEntry> entries = journal.readLast(key, 100);
    assertThat(entries).isEmpty();
  }

  @Test
  void deleteDoesNotAffectOtherJournals() {
    String key1 = journal.journalKey("a-" + System.nanoTime());
    String key2 = journal.journalKey("b-" + System.nanoTime());
    journal.append(key1, "a-event".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.append(key2, "b-event".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    journal.delete(key1);

    assertThat(journal.readLast(key1, 100)).isEmpty();
    assertThat(journal.readLast(key2, 100)).hasSize(1);
  }

  @Test
  void timestampIsPreserved() {
    String key = journal.journalKey("time-" + System.nanoTime());
    journal.append(key, "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    List<RawJournalEntry> entries = journal.readLast(key, 1);
    assertThat(entries).hasSize(1);
    assertThat(entries.getFirst().timestamp()).isNotNull();
  }

  @Test
  void isCompleteReturnsFalseForNonCompletedJournal() {
    String key = journal.journalKey("incomplete-" + System.nanoTime());
    journal.append(key, "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    assertThat(journal.isComplete(key)).isFalse();
  }

  @Test
  void isCompleteReturnsTrueAfterComplete() {
    String key = journal.journalKey("is-complete-" + System.nanoTime());
    journal.append(key, "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.complete(key, Duration.ofHours(1));

    assertThat(journal.isComplete(key)).isTrue();
  }

  @Test
  void journalKeyUsesConfiguredPrefix() {
    assertThat(journal.journalKey("my-stream")).isEqualTo("substrate:journal:my-stream");
  }

  @Test
  void readLastReturnsMoreEntriesThanOneRingbufferReadAllows() {
    String key = journal.journalKey("large-" + System.nanoTime());
    List<String> ids = appendMany(key, 2500);

    assertThat(journal.readLast(key, Integer.MAX_VALUE))
        .extracting(RawJournalEntry::id)
        .containsExactlyElementsOf(ids);
  }

  @Test
  void readAfterStillReadsWhenTheBatchSizeIsLargerThanOneRingbufferReadAllows() {
    journal = new HazelcastJournalSpi(hazelcast, objectMapper, "substrate:journal:", 5000);
    String key = journal.journalKey("large-batch-" + System.nanoTime());
    List<String> ids = appendMany(key, 1500);

    assertThat(journal.readAfter(key, ids.getFirst()))
        .extracting(RawJournalEntry::id)
        .containsExactlyElementsOf(ids.subList(1, ids.size()));
  }

  private List<String> appendMany(String key, int count) {
    List<String> ids = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      ids.add(journal.append(key, new byte[] {1}, Duration.ofHours(1)));
    }
    return ids;
  }
}
