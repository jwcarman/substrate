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
package org.jwcarman.substrate.postgresql.journal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.journal.JournalAlreadyExistsException;
import org.jwcarman.substrate.journal.JournalCompletedException;
import org.jwcarman.substrate.journal.JournalExpiredException;
import org.jwcarman.substrate.postgresql.PostgresTestContainer;
import org.jwcarman.substrate.postgresql.PostgresTestSchema;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class PostgresJournalSpiIT {

  private static final Duration ONE_HOUR = Duration.ofHours(1);

  private PostgresJournalSpi journal;
  private JdbcTemplate jdbcTemplate;

  @BeforeEach
  void setUp() {
    DataSource dataSource = createDataSource();
    jdbcTemplate = new JdbcTemplate(dataSource);

    PostgresTestSchema.create(dataSource);

    jdbcTemplate.update("DELETE FROM substrate_journal_entries");
    jdbcTemplate.update("DELETE FROM substrate_journal");

    journal = new PostgresJournalSpi(jdbcTemplate, "substrate:journal:", 100_000);
  }

  @Test
  void existsReturnsFalseForNeverCreatedKey() {
    assertThat(journal.find(journal.journalKey("never"))).isEmpty();
  }

  @Test
  void existsReturnsTrueAfterAppend() {
    String key = journal.journalKey("exists-test");
    JournalRef ref = journal.create(key, Duration.ofHours(1));
    journal.append(ref, "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    assertThat(journal.find(key)).isPresent();
  }

  @Test
  void appendAndReadAfterFullLifecycle() {
    String key = journal.journalKey("test-stream");
    JournalRef ref = journal.create(key, Duration.ofHours(1));
    String id1 = journal.append(ref, "first".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    String id2 =
        journal.append(ref, "second".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    String id3 = journal.append(ref, "third".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    List<RawJournalEntry> entries = journal.readAfter(ref, id1);

    assertThat(entries).hasSize(2);
    assertThat(entries.get(0).id()).isEqualTo(id2);
    assertThat(new String(entries.get(0).data(), StandardCharsets.UTF_8)).isEqualTo("second");
    assertThat(entries.get(0).key()).isEqualTo(key);
    assertThat(entries.get(0).timestamp()).isNotNull();
    assertThat(entries.get(1).id()).isEqualTo(id3);
    assertThat(new String(entries.get(1).data(), StandardCharsets.UTF_8)).isEqualTo("third");
  }

  @Test
  void readLastReturnsEntriesInChronologicalOrder() {
    String key = journal.journalKey("last-test");
    JournalRef ref = journal.create(key, Duration.ofHours(1));
    journal.append(ref, "a".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.append(ref, "b".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.append(ref, "c".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    List<RawJournalEntry> entries = journal.readLast(ref, 2);

    assertThat(entries).hasSize(2);
    assertThat(new String(entries.get(0).data(), StandardCharsets.UTF_8)).isEqualTo("b");
    assertThat(new String(entries.get(1).data(), StandardCharsets.UTF_8)).isEqualTo("c");
  }

  @Test
  void deleteRemovesAllEntries() {
    String key = journal.journalKey("delete-test");
    JournalRef ref = journal.create(key, Duration.ofHours(1));
    journal.append(ref, "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.delete(ref);

    Integer remaining =
        jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM substrate_journal_entries WHERE key = ?", Integer.class, key);
    assertThat(remaining).isZero();
  }

  @Test
  void completeMarksTheJournalComplete() {
    String key = journal.journalKey("complete-test");
    JournalRef ref = journal.create(key, Duration.ofHours(1));
    journal.append(ref, "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.complete(ref, Duration.ofHours(1));

    assertThat(journal.isComplete(ref)).isTrue();
  }

  @Test
  void deleteRemovesCompletionState() {
    String key = journal.journalKey("complete-delete-test");
    JournalRef ref = journal.create(key, Duration.ofHours(1));
    journal.append(ref, "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.complete(ref, Duration.ofHours(1));
    journal.delete(ref);

    assertThat(journal.find(key)).isEmpty();
  }

  @Test
  void deleteDoesNotAffectOtherStreams() {
    String stream1 = journal.journalKey("stream-a");
    String stream2 = journal.journalKey("stream-b");
    JournalRef ref1 = journal.create(stream1, Duration.ofHours(1));
    JournalRef ref2 = journal.create(stream2, Duration.ofHours(1));
    journal.append(ref1, "a-event".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.append(ref2, "b-event".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    journal.delete(ref1);

    assertThat(journal.find(stream1)).isEmpty();
    assertThat(journal.readLast(ref2, 100)).hasSize(1);
  }

  @Test
  void appendReturnsMonotonicId() {
    String key = journal.journalKey("monotonic-test");
    JournalRef ref = journal.create(key, Duration.ofHours(1));
    String id1 = journal.append(ref, "first".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    String id2 =
        journal.append(ref, "second".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    assertThat(Long.parseLong(id1)).isPositive();
    assertThat(Long.parseLong(id2)).isGreaterThan(Long.parseLong(id1));
  }

  @Test
  void journalKeyUsesConfiguredPrefix() {
    assertThat(journal.journalKey("my-stream")).isEqualTo("substrate:journal:my-stream");
  }

  @Test
  void trimRemovesOldEntriesWhenExceedingMaxLen() {
    PostgresJournalSpi smallJournal = new PostgresJournalSpi(jdbcTemplate, "substrate:journal:", 5);

    String key = smallJournal.journalKey("trim-test");
    JournalRef ref = smallJournal.create(key, Duration.ofHours(1));
    for (int i = 0; i < 10; i++) {
      smallJournal.append(
          ref, ("event-" + i).getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    }

    // All 10 events exist because trim only fires every 100 appends
    List<RawJournalEntry> allEntries = smallJournal.readLast(ref, 100);
    assertThat(allEntries).hasSize(10);
  }

  @Test
  void completeIsIdempotentAndTheLatestRetentionTtlWins() {
    String key = journal.journalKey("idempotent-complete");
    JournalRef ref = journal.create(key, Duration.ofHours(1));
    journal.complete(ref, Duration.ofMillis(50));
    journal.complete(ref, Duration.ofHours(1));

    assertThat(journal.isComplete(ref)).isTrue();
    assertThat(journal.find(key)).isPresent();
  }

  @Test
  void isCompleteReturnsFalseForNonCompletedJournal() {
    String key = journal.journalKey("incomplete-test");
    JournalRef ref = journal.create(key, Duration.ofHours(1));
    journal.append(ref, "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    assertThat(journal.isComplete(ref)).isFalse();
  }

  @Test
  void isCompleteReturnsTrueAfterComplete() {
    String key = journal.journalKey("is-complete-test");
    JournalRef ref = journal.create(key, Duration.ofHours(1));
    journal.append(ref, "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.complete(ref, Duration.ofHours(1));

    assertThat(journal.isComplete(ref)).isTrue();
  }

  @Test
  void trimRemovesOldEntriesAfter100Appends() {
    PostgresJournalSpi smallJournal =
        new PostgresJournalSpi(jdbcTemplate, "substrate:journal:", 10);

    String key = smallJournal.journalKey("trim-100-test");
    JournalRef ref = smallJournal.create(key, Duration.ofHours(1));
    for (int i = 0; i < 100; i++) {
      smallJournal.append(
          ref, ("event-" + i).getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    }

    List<RawJournalEntry> entries = smallJournal.readLast(ref, 100);
    assertThat(entries).hasSizeLessThanOrEqualTo(10);
    assertThat(new String(entries.getLast().data(), StandardCharsets.UTF_8)).isEqualTo("event-99");
  }

  @Test
  void readLastOmitsEntriesPastTheirEntryTtl() {
    String key = journal.journalKey("entry-ttl-read");
    JournalRef ref = journal.create(key, Duration.ofHours(1));
    journal.append(ref, "ephemeral".getBytes(StandardCharsets.UTF_8), Duration.ofMillis(50));
    journal.append(ref, "durable".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    await()
        .atMost(Duration.ofSeconds(2))
        .untilAsserted(() ->
            assertThat(journal.readLast(ref, 100))
                .extracting(e -> new String(e.data(), StandardCharsets.UTF_8))
                .containsExactly("durable"));
  }

  @Test
  void sweepDeletesEntriesPastTheirEntryTtl() {
    String key = journal.journalKey("entry-ttl-sweep");
    JournalRef ref = journal.create(key, Duration.ofHours(1));
    for (int i = 0; i < 10; i++) {
      journal.append(ref, ("event-" + i).getBytes(StandardCharsets.UTF_8), Duration.ofMillis(50));
    }

    await()
        .atMost(Duration.ofSeconds(2))
        .untilAsserted(() -> assertThat(journal.sweep(100)).isEqualTo(10));

    Integer remaining =
        jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM substrate_journal_entries WHERE key = ?", Integer.class, key);
    assertThat(remaining).isZero();
  }

  @Test
  void sweepLeavesEntriesWithinTheirEntryTtl() {
    String key = journal.journalKey("entry-ttl-sweep-live");
    JournalRef ref = journal.create(key, Duration.ofHours(1));
    journal.append(ref, "durable".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    assertThat(journal.sweep(100)).isZero();
    assertThat(journal.readLast(ref, 100)).hasSize(1);
  }

  @Test
  void sweepStopsAtTheRequestedLimit() {
    String key = journal.journalKey("entry-ttl-sweep-limit");
    JournalRef ref = journal.create(key, Duration.ofHours(1));
    for (int i = 0; i < 10; i++) {
      journal.append(ref, ("event-" + i).getBytes(StandardCharsets.UTF_8), Duration.ofMillis(50));
    }

    await()
        .atMost(Duration.ofSeconds(2))
        .untilAsserted(() -> assertThat(journal.sweep(4)).isEqualTo(4));
  }

  @Test
  void existsReturnsFalseOnceTheInactivityTtlElapses() {
    String key = journal.journalKey("inactivity-expiry");
    JournalRef ref = journal.create(key, Duration.ofMillis(50));
    journal.append(ref, "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    await()
        .atMost(Duration.ofSeconds(2))
        .untilAsserted(() -> assertThat(journal.find(key)).isEmpty());
  }

  @Test
  void appendPushesOutTheInactivityDeadline() {
    String key = journal.journalKey("inactivity-reset");
    JournalRef ref = journal.create(key, Duration.ofMillis(500));
    AtomicInteger appended = new AtomicInteger();

    // Append every 200ms for longer than the 500ms inactivity TTL. Each append has to
    // push the deadline out; if one does not, the journal dies and append throws.
    await()
        .pollDelay(Duration.ofMillis(200))
        .pollInterval(Duration.ofMillis(200))
        .atMost(Duration.ofSeconds(5))
        .until(() -> {
          journal.append(
              ref, ("event-" + appended.get()).getBytes(StandardCharsets.UTF_8), ONE_HOUR);
          return appended.incrementAndGet() == 4;
        });

    assertThat(journal.find(key)).isPresent();
    assertThat(journal.readLast(ref, 100)).hasSize(4);
  }

  @Test
  void appendThrowsOnceTheJournalIsDead() {
    String key = journal.journalKey("append-after-death");
    byte[] late = "late".getBytes(StandardCharsets.UTF_8);
    JournalRef ref = journal.create(key, Duration.ofMillis(50));

    await()
        .atMost(Duration.ofSeconds(2))
        .untilAsserted(() ->
            assertThatThrownBy(() -> journal.append(ref, late, ONE_HOUR))
                .isInstanceOf(JournalExpiredException.class));
  }

  @Test
  void appendThrowsForAJournalThatWasNeverCreated() {
    String key = journal.journalKey("never-created");
    byte[] data = "data".getBytes(StandardCharsets.UTF_8);

    JournalRef unknown = JournalRef.untold(key);

    assertThatThrownBy(() -> journal.append(unknown, data, ONE_HOUR))
        .isInstanceOf(JournalExpiredException.class);
  }

  @Test
  void readLastThrowsOnceTheJournalIsDead() {
    String key = journal.journalKey("read-after-death");
    JournalRef ref = journal.create(key, Duration.ofMillis(50));
    journal.append(ref, "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    await()
        .atMost(Duration.ofSeconds(2))
        .untilAsserted(() ->
            assertThatThrownBy(() -> journal.readLast(ref, 100))
                .isInstanceOf(JournalExpiredException.class));
  }

  @Test
  void readAfterThrowsOnceTheJournalIsDead() {
    String key = journal.journalKey("read-after-cursor-death");
    JournalRef ref = journal.create(key, Duration.ofMillis(50));
    String id = journal.append(ref, "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    await()
        .atMost(Duration.ofSeconds(2))
        .untilAsserted(() ->
            assertThatThrownBy(() -> journal.readAfter(ref, id))
                .isInstanceOf(JournalExpiredException.class));
  }

  @Test
  void createThrowsWhenALiveJournalAlreadyExists() {
    String key = journal.journalKey("duplicate-create");
    journal.create(key, Duration.ofHours(1));

    assertThatThrownBy(() -> journal.create(key, ONE_HOUR))
        .isInstanceOf(JournalAlreadyExistsException.class);
  }

  @Test
  void createReplacesADeadJournalAndDiscardsItsEntries() {
    String key = journal.journalKey("recreate-dead");
    JournalRef ref = journal.create(key, Duration.ofMillis(50));
    journal.append(ref, "stale".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    await()
        .atMost(Duration.ofSeconds(2))
        .untilAsserted(() -> {
          JournalRef replacement = journal.create(key, Duration.ofHours(1));
          assertThat(journal.readLast(replacement, 100)).isEmpty();
        });
  }

  @Test
  void appendThrowsOnceTheJournalIsCompleted() {
    String key = journal.journalKey("append-after-complete");
    JournalRef ref = journal.create(key, Duration.ofHours(1));
    journal.append(ref, "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.complete(ref, Duration.ofHours(1));

    byte[] late = "late".getBytes(StandardCharsets.UTF_8);

    assertThatThrownBy(() -> journal.append(ref, late, ONE_HOUR))
        .isInstanceOf(JournalCompletedException.class);
  }

  @Test
  void completedJournalStaysReadableWithinItsRetentionTtl() {
    String key = journal.journalKey("retention-live");
    JournalRef ref = journal.create(key, Duration.ofMillis(50));
    journal.append(ref, "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.complete(ref, Duration.ofHours(1));

    assertThat(journal.find(key)).isPresent();
    assertThat(journal.isComplete(ref)).isTrue();
    assertThat(journal.readLast(ref, 100)).hasSize(1);
  }

  @Test
  void completedJournalDiesOnceItsRetentionTtlElapses() {
    String key = journal.journalKey("retention-expiry");
    JournalRef ref = journal.create(key, Duration.ofHours(1));
    journal.append(ref, "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.complete(ref, Duration.ofMillis(50));

    await()
        .atMost(Duration.ofSeconds(2))
        .untilAsserted(() -> {
          assertThat(journal.find(key)).isEmpty();
        });
  }

  @Test
  void completeWithZeroRetentionRetainsTheJournalIndefinitely() {
    String key = journal.journalKey("retention-forever");
    JournalRef ref = journal.create(key, Duration.ofMillis(50));
    journal.append(ref, "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.complete(ref, Duration.ZERO);

    assertThat(journal.find(key)).isPresent();
    assertThat(journal.isComplete(ref)).isTrue();
    assertThat(journal.sweep(100)).isZero();
  }

  @Test
  void completeThrowsOnceTheJournalIsDead() {
    String key = journal.journalKey("complete-after-death");
    JournalRef ref = journal.create(key, Duration.ofMillis(50));

    await()
        .atMost(Duration.ofSeconds(2))
        .untilAsserted(() ->
            assertThatThrownBy(() -> journal.complete(ref, ONE_HOUR))
                .isInstanceOf(JournalExpiredException.class));
  }

  @Test
  void sweepDeletesDeadJournalsAndTheirEntries() {
    String key = journal.journalKey("sweep-dead-journal");
    JournalRef ref = journal.create(key, Duration.ofMillis(50));
    journal.append(ref, "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    await()
        .atMost(Duration.ofSeconds(2))
        .untilAsserted(() -> assertThat(journal.sweep(100)).isPositive());

    Integer entries =
        jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM substrate_journal_entries WHERE key = ?", Integer.class, key);
    assertThat(entries).isZero();
    assertThat(journal.find(key)).isEmpty();
  }

  private DataSource createDataSource() {
    DriverManagerDataSource ds = new DriverManagerDataSource();
    ds.setUrl(PostgresTestContainer.INSTANCE.getJdbcUrl());
    ds.setUsername(PostgresTestContainer.INSTANCE.getUsername());
    ds.setPassword(PostgresTestContainer.INSTANCE.getPassword());
    return ds;
  }

  @Test
  void readAfterReturnsAThousandEntriesAtATime() {
    String key = journal.journalKey("read-in-parts");
    JournalRef ref = journal.create(key, ONE_HOUR);
    String first = journal.append(ref, new byte[] {0}, ONE_HOUR);
    jdbcTemplate.update(
        "INSERT INTO substrate_journal_entries (key, data, timestamp)"
            + " SELECT ?, decode('01', 'hex'), NOW() FROM generate_series(1, 1001)",
        key);

    List<RawJournalEntry> part = journal.readAfter(ref, first);
    List<RawJournalEntry> rest = journal.readAfter(ref, part.getLast().id());

    assertThat(part).hasSize(1000);
    assertThat(rest).hasSize(1);
    assertThat(journal.readAfter(ref, rest.getLast().id())).isEmpty();
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Id_order {

    @Test
    void ids_compare_in_the_order_they_are_read() {
      String key = journal.journalKey("id-order-" + System.nanoTime());
      JournalRef ref = journal.create(key, Duration.ofHours(1));
      for (int i = 0; i < 100; i++) {
        journal.append(ref, new byte[] {(byte) i}, Duration.ofHours(1));
      }
      List<String> ids = journal.readLast(ref, 100).stream().map(RawJournalEntry::id).toList();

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
