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
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.within;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.dynamodb.DynamoDbTestContainer;
import org.jwcarman.substrate.dynamodb.Tampering;
import org.jwcarman.substrate.journal.JournalExpiredException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BatchWriteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.BatchWriteItemResponse;

@DisplayNameGeneration(ReplaceUnderscores.class)
class DynamoDbJournalSweepIT {

  private static final Duration LONG = Duration.ofMinutes(30);
  private static final Duration SHORT = Duration.ofMillis(300);
  private static final long HOUR = Duration.ofHours(1).toMillis();
  private static final DynamoDbClient CLIENT = DynamoDbTestContainer.client();

  private final String table = "sweep-" + UUID.randomUUID();
  private final Tampering tampering = new Tampering();
  private final DynamoDbJournalSpi spi = node(DynamoDbTestContainer.client(tampering));
  private final String key = "sweep:journal";

  private DynamoDbJournalSpi node(DynamoDbClient client) {
    return new DynamoDbJournalSpi(client, "sweep:", table);
  }

  @BeforeEach
  void createTable() {
    spi.createTable();
  }

  @Test
  void a_dead_journal_is_removed_an_hour_after_its_end() throws Exception {
    JournalRef journal = spi.create(key, SHORT);
    append(journal, 30);
    Thread.sleep(SHORT.plusMillis(50));
    age(journal);

    assertThat(spi.sweep(10)).isEqualTo(1);

    assertThat(links(journal)).hasSize(1);
    assertThat(due(key)).isCloseTo(System.currentTimeMillis() + HOUR, within(5_000L));
    assertThat(spi.sweep(10)).isZero();

    setDue(key, 0);
    assertThat(spi.sweep(10)).isEqualTo(1);
    assertThat(items()).isEmpty();
  }

  @Test
  void a_journal_that_was_removed_takes_no_more_entries() {
    JournalRef journal = spi.create(key, LONG);
    append(journal, 3);
    spi.delete(journal);
    sweepEverything(key);
    assertThat(items()).isEmpty();
    DynamoDbJournalSpi other = node(CLIENT);

    assertThatExceptionOfType(JournalExpiredException.class)
        .isThrownBy(() -> other.append(journal, new byte[1], LONG));

    assertThat(items()).isEmpty();
  }

  @Test
  void a_live_journal_is_looked_at_again_later() {
    JournalRef journal = spi.create(key, LONG);
    List<String> ids = append(journal, 3);
    setDue(key, 0);

    assertThat(spi.sweep(10)).isZero();

    assertThat(ids(journal)).isEqualTo(ids);
    assertThat(due(key)).isCloseTo(System.currentTimeMillis() + LONG.toMillis(), within(5_000L));
  }

  @Test
  void a_live_journal_is_not_looked_at_all_the_time() {
    spi.create(key, Duration.ofMinutes(1));
    setDue(key, 0);

    assertThat(spi.sweep(10)).isZero();

    assertThat(due(key)).isCloseTo(System.currentTimeMillis() + 300_000, within(5_000L));
  }

  @Test
  void a_journal_that_stays_for_ever_is_looked_at_once_a_day() {
    JournalRef journal = spi.create(key, LONG);
    spi.complete(journal, Duration.ZERO);
    setDue(key, 0);

    assertThat(spi.sweep(10)).isZero();

    assertThat(spi.isComplete(journal)).isTrue();
    assertThat(due(key)).isCloseTo(System.currentTimeMillis() + 24 * HOUR, within(5_000L));
  }

  @Test
  void a_journal_that_would_stay_for_ever_goes_once_it_is_deleted() {
    JournalRef journal = spi.create(key, LONG);
    spi.complete(journal, Duration.ZERO);
    setDue(key, 0);
    spi.sweep(10);

    spi.delete(journal);

    assertThat(due(key)).isCloseTo(System.currentTimeMillis() + 60_000, within(5_000L));
    sweepEverything(key);
    assertThat(items()).isEmpty();
  }

  @Test
  void a_completed_journal_goes_after_its_retention() {
    JournalRef journal = spi.create(key, LONG);

    spi.complete(journal, Duration.ofMinutes(10));

    assertThat(due(key)).isCloseTo(System.currentTimeMillis() + 600_000, within(5_000L));
  }

  @Test
  void a_longer_retention_does_not_need_an_earlier_look() {
    JournalRef journal = spi.create(key, LONG);
    long before = due(key);

    spi.complete(journal, Duration.ofDays(1));

    assertThat(due(key)).isEqualTo(before);
  }

  @Test
  void a_delete_removes_what_is_not_young() {
    JournalRef journal = spi.create(key, LONG);
    append(journal, 60);
    age(journal);
    append(journal, 2);

    spi.delete(journal);

    assertThat(links(journal)).hasSize(3);
  }

  @Test
  void the_leftover_of_a_reused_name_goes() {
    JournalRef old = spi.create(key, LONG);
    append(old, 3);
    spi.delete(old);
    JournalRef journal = spi.create(key, LONG);
    List<String> ids = append(journal, 2);

    sweepEverything("leftover:" + old.token());

    assertThat(links(old)).isEmpty();
    assertThat(ids(journal)).isEqualTo(ids);
    // The name, the first link and two entries.
    assertThat(items()).hasSize(4);
  }

  @Test
  void unprocessed_deletes_are_tried_again() {
    JournalRef journal = spi.create(key, LONG);
    append(journal, 3);
    age(journal);
    AtomicBoolean done = new AtomicBoolean();
    tampering.changeAnswers(answer ->
        answer instanceof BatchWriteItemResponse && done.compareAndSet(false, true)
            ? BatchWriteItemResponse.builder()
                .unprocessedItems(batches().getLast().requestItems())
                .build()
            : answer);

    spi.delete(journal);

    assertThat(batches()).hasSize(2);
    assertThat(batches().getFirst().requestItems()).isEqualTo(batches().getLast().requestItems());
  }

  @Test
  void deletes_that_are_never_processed_are_an_error() {
    JournalRef journal = spi.create(key, LONG);
    append(journal, 1);
    age(journal);
    tampering.changeAnswers(answer ->
        answer instanceof BatchWriteItemResponse
            ? BatchWriteItemResponse.builder()
                .unprocessedItems(batches().getLast().requestItems())
                .build()
            : answer);

    assertThatExceptionOfType(IllegalStateException.class)
        .isThrownBy(() -> spi.delete(journal))
        .withMessageContaining(table);

    assertThat(batches()).hasSize(10);
    assertThat(spi.find(key)).isEmpty();
  }

  @Test
  void no_more_are_swept_than_asked_for() {
    deadJournals(7);

    assertThat(spi.sweep(3)).isEqualTo(3);
    assertThat(spi.sweep(3)).isEqualTo(3);
    assertThat(spi.sweep(3)).isEqualTo(1);
    assertThat(spi.sweep(3)).isZero();
  }

  @Test
  void two_nodes_can_sweep_at_once() throws Exception {
    deadJournals(40);
    List<Integer> swept = new ArrayList<>();
    try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
      List<Future<Integer>> sweeps =
          Stream.of(spi, node(CLIENT)).map(node -> pool.submit(() -> node.sweep(100))).toList();
      for (Future<Integer> sweep : sweeps) {
        swept.add(sweep.get());
      }
    }

    assertThat(swept.stream().mapToInt(Integer::intValue).sum()).isEqualTo(40);
  }

  private void deadJournals(int count) {
    for (int i = 0; i < count; i++) {
      spi.delete(spi.create(key + i, LONG));
      setDue(key + i, 0);
    }
  }

  private void sweepEverything(String item) {
    setDue(item, 0);
    assertThat(spi.sweep(10)).isEqualTo(1);
    setDue(item, 0);
    assertThat(spi.sweep(10)).isEqualTo(1);
  }

  private List<String> append(JournalRef journal, int count) {
    return IntStream.range(0, count).mapToObj(_ -> spi.append(journal, new byte[1], LONG)).toList();
  }

  private List<String> ids(JournalRef journal) {
    return spi.readAfter(journal, "0").stream().map(RawJournalEntry::id).toList();
  }

  private List<BatchWriteItemRequest> batches() {
    return tampering.requests().stream()
        .filter(BatchWriteItemRequest.class::isInstance)
        .map(BatchWriteItemRequest.class::cast)
        .toList();
  }

  private List<Map<String, AttributeValue>> items() {
    return CLIENT.scanPaginator(scan -> scan.tableName(table)).items().stream().toList();
  }

  private List<Map<String, AttributeValue>> links(JournalRef journal) {
    return items().stream()
        .filter(item -> item.get("p").s().equals("entries:" + journal.token()))
        .toList();
  }

  /** Makes all links of a journal older than a minute. */
  private void age(JournalRef journal) {
    for (Map<String, AttributeValue> link : links(journal)) {
      set(link.get("p").s(), Long.parseLong(link.get("n").n()), "time", 1);
    }
  }

  private void setDue(String item, long due) {
    set(item, 0, "due", due);
  }

  private void set(String partition, long number, String attribute, long value) {
    CLIENT.updateItem(update ->
        update
            .tableName(table)
            .key(JournalTable.key(partition, number))
            .updateExpression("SET #a = :v")
            .conditionExpression("attribute_exists(p)")
            .expressionAttributeNames(Map.of("#a", attribute))
            .expressionAttributeValues(Map.of(":v", JournalTable.number(value))));
  }

  private long due(String item) {
    return JournalTable.numberIn(
        CLIENT
            .getItem(
                get -> get.tableName(table).key(JournalTable.key(item, 0)).consistentRead(true))
            .item(),
        "due");
  }
}
