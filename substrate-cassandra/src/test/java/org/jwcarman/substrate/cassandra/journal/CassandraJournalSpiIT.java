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
package org.jwcarman.substrate.cassandra.journal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNoException;

import com.datastax.oss.driver.api.core.CqlIdentifier;
import com.datastax.oss.driver.api.core.CqlSession;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.cassandra.CassandraTestContainer;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;

class CassandraJournalSpiIT {

  private static CqlSession session;
  private static CassandraJournalSpi journal;

  @BeforeAll
  static void openSession() {
    session =
        CqlSession.builder()
            .addContactPoint(
                new InetSocketAddress(
                    CassandraTestContainer.INSTANCE.getHost(),
                    CassandraTestContainer.INSTANCE.getMappedPort(9042)))
            .withLocalDatacenter("datacenter1")
            .withKeyspace(CqlIdentifier.fromCql("substrate_test"))
            .build();
    journal =
        new CassandraJournalSpi(session, "substrate:journal:", "substrate_journal", Duration.ZERO);
  }

  @AfterAll
  static void closeSession() {
    if (session != null) {
      session.close();
    }
  }

  @BeforeEach
  void truncate() {
    session.execute("TRUNCATE substrate_journal");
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
  void appendReturnsTimeuuidId() {
    String key = journal.journalKey("append-test");
    String id =
        journal.append(
            JournalRef.untold(key), "hello".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    UUID uuid = UUID.fromString(id);
    assertThat(uuid.version()).isEqualTo(1);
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

    UUID uuid1 = UUID.fromString(id1);
    UUID uuid2 = UUID.fromString(id2);
    assertThat(uuid2.timestamp()).isGreaterThanOrEqualTo(uuid1.timestamp());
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
    UUID dummyUuid = com.datastax.oss.driver.api.core.uuid.Uuids.timeBased();
    List<RawJournalEntry> entries = journal.readAfter(JournalRef.untold(key), dummyUuid.toString());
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

    // Completion marker should not appear in readLast
    List<RawJournalEntry> entries = journal.readLast(JournalRef.untold(key), 100);
    assertThat(entries).hasSize(1);
    assertThat(new String(entries.getFirst().data(), StandardCharsets.UTF_8)).isEqualTo("data");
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
  void appendWithTtlDoesNotError() {
    CassandraJournalSpi ttlJournal =
        new CassandraJournalSpi(
            session, "substrate:journal:", "substrate_journal", Duration.ofHours(1));

    String key = ttlJournal.journalKey("ttl-test");
    String id =
        ttlJournal.append(
            JournalRef.untold(key),
            "ttl-event".getBytes(StandardCharsets.UTF_8),
            Duration.ofHours(1));
    assertThat(id).isNotEmpty();

    List<RawJournalEntry> entries = ttlJournal.readLast(JournalRef.untold(key), 1);
    assertThat(entries).hasSize(1);
    assertThat(new String(entries.getFirst().data(), StandardCharsets.UTF_8))
        .isEqualTo("ttl-event");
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
  void journalKeyUsesConfiguredPrefix() {
    assertThat(journal.journalKey("my-stream")).isEqualTo("substrate:journal:my-stream");
  }

  @Test
  void schemaAutoCreationHandlesExistingTable() {
    // createSchema was already called in setUp; calling again should not throw
    assertThatNoException().isThrownBy(() -> journal.createSchema());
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

    @Test
    void ids_of_the_same_moment_compare_as_cassandra_sorts_them() {
      String key = journal.journalKey("id-order-same-moment-" + System.nanoTime());
      List<UUID> ids =
          List.of(
              UUID.fromString("5c1d3e90-c6f0-11f0-8f00-000000000001"),
              UUID.fromString("5c1d3e90-c6f0-11f0-8f00-7f0000000001"),
              UUID.fromString("5c1d3e90-c6f0-11f0-8f00-800000000001"),
              UUID.fromString("5c1d3e90-c6f0-11f0-bf00-000000000001"));
      ids.forEach(id ->
          session.execute(
              "INSERT INTO substrate_journal (key, entry_id, data, timestamp)"
                  + " VALUES (?, ?, ?, ?)",
              key,
              id,
              ByteBuffer.wrap(new byte[] {1}),
              Instant.now()));

      List<String> stored =
          journal.readLast(JournalRef.untold(key), 10).stream().map(RawJournalEntry::id).toList();

      assertThat(stored).hasSize(4);
      assertThat(ids.stream().map(UUID::toString).sorted(journal.idOrder()))
          .containsExactlyElementsOf(stored);
    }
  }
}
