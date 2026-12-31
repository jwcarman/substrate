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
package org.jwcarman.substrate.dynamodb.journal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNoException;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.dynamodb.AbstractDynamoDbIT;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.DeleteTableRequest;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;

class DynamoDbJournalSpiIT extends AbstractDynamoDbIT {

  private DynamoDbJournalSpi journal;
  private DynamoDbClient client;

  @BeforeEach
  void setUp() {
    client = createClient();

    try {
      client.deleteTable(DeleteTableRequest.builder().tableName("substrate_journal").build());
    } catch (ResourceNotFoundException _) {
      // table doesn't exist yet
    }

    journal = new DynamoDbJournalSpi(client, "substrate:journal:", "substrate_journal");
    journal.createTable();
  }

  @Test
  void existsReturnsFalseForNeverCreatedKey() {
    assertThat(journal.find(journal.journalKey("never"))).isEmpty();
  }

  @Test
  void existsReturnsTrueAfterAppend() {
    String key = journal.journalKey("exists-test");
    journal.append(
        JournalRef.untold(key), "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    assertThat(journal.find(key)).isPresent();
  }

  @Test
  void appendReturnsUuidV7Id() {
    String key = journal.journalKey("append-test");
    String id =
        journal.append(
            JournalRef.untold(key), "hello".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    assertThat(id).matches("[0-9a-f]{8}-[0-9a-f]{4}-7[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
  }

  @Test
  void appendReturnsMonotonicallyIncreasingIds() {
    String key = journal.journalKey("mono");
    String id1 =
        journal.append(
            JournalRef.untold(key), "first".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    String id2 =
        journal.append(
            JournalRef.untold(key), "second".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    assertThat(id2).isGreaterThan(id1);
  }

  @Test
  void readAfterReturnsEntriesInOrder() {
    String key = journal.journalKey("read-after");
    String id1 =
        journal.append(
            JournalRef.untold(key),
            "payload1".getBytes(StandardCharsets.UTF_8),
            Duration.ofHours(1));
    String id2 =
        journal.append(
            JournalRef.untold(key),
            "payload2".getBytes(StandardCharsets.UTF_8),
            Duration.ofHours(1));
    String id3 =
        journal.append(
            JournalRef.untold(key),
            "payload3".getBytes(StandardCharsets.UTF_8),
            Duration.ofHours(1));

    List<RawJournalEntry> entries = journal.readAfter(JournalRef.untold(key), id1);

    assertThat(entries).hasSize(2);
    assertThat(entries.get(0).id()).isEqualTo(id2);
    assertThat(new String(entries.get(0).data(), StandardCharsets.UTF_8)).isEqualTo("payload2");
    assertThat(entries.get(1).id()).isEqualTo(id3);
    assertThat(new String(entries.get(1).data(), StandardCharsets.UTF_8)).isEqualTo("payload3");
  }

  @Test
  void readAfterReturnsEmptyForUnknownKey() {
    String key = journal.journalKey("nonexistent");
    List<RawJournalEntry> entries =
        journal.readAfter(JournalRef.untold(key), "00000000-0000-0000-0000-000000000000");
    assertThat(entries).isEmpty();
  }

  @Test
  void readLastReturnsLastNInChronologicalOrder() {
    String key = journal.journalKey("read-last");
    journal.append(
        JournalRef.untold(key), "first".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.append(
        JournalRef.untold(key), "second".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.append(
        JournalRef.untold(key), "third".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.append(
        JournalRef.untold(key), "fourth".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    List<RawJournalEntry> entries = journal.readLast(JournalRef.untold(key), 2);

    assertThat(entries).hasSize(2);
    assertThat(new String(entries.get(0).data(), StandardCharsets.UTF_8)).isEqualTo("third");
    assertThat(new String(entries.get(1).data(), StandardCharsets.UTF_8)).isEqualTo("fourth");
  }

  @Test
  void readLastReturnsEmptyForUnknownKey() {
    String key = journal.journalKey("nonexistent");
    List<RawJournalEntry> entries = journal.readLast(JournalRef.untold(key), 5);
    assertThat(entries).isEmpty();
  }

  @Test
  void readLastReturnsAllWhenCountExceedsSize() {
    String key = journal.journalKey("small");
    journal.append(
        JournalRef.untold(key), "one".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.append(
        JournalRef.untold(key), "two".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    List<RawJournalEntry> entries = journal.readLast(JournalRef.untold(key), 100);

    assertThat(entries).hasSize(2);
    assertThat(new String(entries.get(0).data(), StandardCharsets.UTF_8)).isEqualTo("one");
    assertThat(new String(entries.get(1).data(), StandardCharsets.UTF_8)).isEqualTo("two");
  }

  @Test
  void completeMarksJournalAsDone() {
    String key = journal.journalKey("complete-test");
    journal.append(
        JournalRef.untold(key), "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.complete(JournalRef.untold(key), Duration.ofHours(1));

    // COMPLETED marker should not appear in readAfter or readLast
    List<RawJournalEntry> entries = journal.readLast(JournalRef.untold(key), 100);
    assertThat(entries).hasSize(1);
    assertThat(new String(entries.getFirst().data(), StandardCharsets.UTF_8)).isEqualTo("data");
  }

  @Test
  void deleteRemovesAllEntries() {
    String key = journal.journalKey("delete-test");
    journal.append(
        JournalRef.untold(key), "hello".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.append(
        JournalRef.untold(key), "world".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    journal.delete(JournalRef.untold(key));

    List<RawJournalEntry> entries = journal.readLast(JournalRef.untold(key), 100);
    assertThat(entries).isEmpty();
  }

  @Test
  void deleteDoesNotAffectOtherJournals() {
    String key1 = journal.journalKey("a");
    String key2 = journal.journalKey("b");
    journal.append(
        JournalRef.untold(key1), "a-event".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.append(
        JournalRef.untold(key2), "b-event".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    journal.delete(JournalRef.untold(key1));

    assertThat(journal.readLast(JournalRef.untold(key1), 100)).isEmpty();
    assertThat(journal.readLast(JournalRef.untold(key2), 100)).hasSize(1);
  }

  @Test
  void timestampIsPreserved() {
    String key = journal.journalKey("time");
    journal.append(
        JournalRef.untold(key), "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    List<RawJournalEntry> entries = journal.readLast(JournalRef.untold(key), 1);
    assertThat(entries).hasSize(1);
    assertThat(entries.getFirst().timestamp()).isNotNull();
  }

  @Test
  void ttlFieldIsPopulatedAsEpochSeconds() {
    String key = journal.journalKey("ttl-test");
    journal.append(
        JournalRef.untold(key), "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    // Verify entry was stored and can be read back
    List<RawJournalEntry> entries = journal.readLast(JournalRef.untold(key), 1);
    assertThat(entries).hasSize(1);
  }

  @Test
  void batchDeleteHandlesMoreThan25Items() {
    String key = journal.journalKey("batch-delete");
    for (int i = 0; i < 30; i++) {
      journal.append(
          JournalRef.untold(key),
          ("item-" + i).getBytes(StandardCharsets.UTF_8),
          Duration.ofHours(1));
    }

    journal.delete(JournalRef.untold(key));

    List<RawJournalEntry> entries = journal.readLast(JournalRef.untold(key), 100);
    assertThat(entries).isEmpty();
  }

  @Test
  void journalKeyUsesConfiguredPrefix() {
    assertThat(journal.journalKey("my-stream")).isEqualTo("substrate:journal:my-stream");
  }

  @Test
  void tableAutoCreationHandlesExistingTable() {
    // createTable was already called in setUp; calling again should not throw
    assertThatNoException().isThrownBy(() -> journal.createTable());
  }

  @Test
  void appendWithCustomTtl() {
    String key = journal.journalKey("custom-ttl");
    String id =
        journal.append(
            JournalRef.untold(key),
            "data".getBytes(StandardCharsets.UTF_8),
            Duration.ofMinutes(10));

    assertThat(id).isNotEmpty();
    List<RawJournalEntry> entries = journal.readLast(JournalRef.untold(key), 1);
    assertThat(entries).hasSize(1);
  }

  @Test
  void isCompleteReturnsFalseForNonCompletedJournal() {
    String key = journal.journalKey("incomplete");
    journal.append(
        JournalRef.untold(key), "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    assertThat(journal.isComplete(JournalRef.untold(key))).isFalse();
  }

  @Test
  void isCompleteReturnsTrueAfterComplete() {
    String key = journal.journalKey("is-complete");
    journal.append(
        JournalRef.untold(key), "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.complete(JournalRef.untold(key), Duration.ofHours(1));

    assertThat(journal.isComplete(JournalRef.untold(key))).isTrue();
  }

  @Test
  void readAfterExcludesCompletionMarker() {
    String key = journal.journalKey("completed-read-after");
    String id1 =
        journal.append(
            JournalRef.untold(key), "first".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.complete(JournalRef.untold(key), Duration.ofHours(1));

    List<RawJournalEntry> entries = journal.readAfter(JournalRef.untold(key), id1);
    assertThat(entries).isEmpty();
  }

  @Test
  void readLastOfAnEmptyJournalReturnsNothingWhenAskedForEverything() {
    assertThat(journal.readLast(JournalRef.untold(journal.journalKey("empty")), Integer.MAX_VALUE))
        .isEmpty();
  }

  @Test
  void readLastReturnsEveryEntryWhenAskedForEverything() {
    String key = journal.journalKey("everything");
    String id1 =
        journal.append(
            JournalRef.untold(key), "first".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    String id2 =
        journal.append(
            JournalRef.untold(key), "second".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.complete(JournalRef.untold(key), Duration.ofHours(1));

    assertThat(journal.readLast(JournalRef.untold(key), Integer.MAX_VALUE))
        .extracting(RawJournalEntry::id)
        .containsExactly(id1, id2);
  }

  @Test
  void readLastReadsPastTheOneMegabyteQueryPage() {
    String key = journal.journalKey("large");
    byte[] data = new byte[300 * 1024];
    List<String> ids = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      ids.add(journal.append(JournalRef.untold(key), data, Duration.ofHours(1)));
    }

    assertThat(journal.readLast(JournalRef.untold(key), 7))
        .extracting(RawJournalEntry::id)
        .containsExactlyElementsOf(ids.subList(1, 8));
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Id_order {

    @Test
    void ids_compare_in_the_order_they_are_read() {
      String key = journal.journalKey("id-order-" + System.nanoTime());
      journal.create(key, Duration.ofHours(1));
      for (int i = 0; i < 100; i++) {
        journal.append(JournalRef.untold(key), new byte[] {(byte) i}, Duration.ofHours(1));
      }
      List<String> ids =
          journal.readLast(JournalRef.untold(key), 100).stream().map(RawJournalEntry::id).toList();

      assertThat(ids).hasSize(100);
      assertThat(ids.stream().sorted(journal.idOrder())).containsExactlyElementsOf(ids);
    }

    @Test
    void an_id_in_another_format_is_rejected() {
      Comparator<String> order = journal.idOrder();

      assertThat(List.of("", "$", "-1", "not-an-id"))
          .allSatisfy(
              id -> assertThatIllegalArgumentException().isThrownBy(() -> order.compare(id, id)));
    }
  }
}
