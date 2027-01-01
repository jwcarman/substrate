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
import static org.assertj.core.api.Assertions.assertThatException;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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
import software.amazon.awssdk.core.SdkResponse;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BatchWriteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.BatchWriteItemResponse;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.WriteRequest;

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

    assertThat(links(journal))
        .singleElement()
        .satisfies(last -> assertThat(last.get("kind").s()).isEqualTo("gone"));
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

  /** Another node may remember an older link as the newest, and must not find its number free. */
  @Test
  void young_links_stay_until_the_second_step() {
    JournalRef journal = spi.create(key, LONG);
    append(journal, 60);
    age(journal);
    append(journal, 2);
    spi.delete(journal);
    setDue(key, 0);

    assertThat(spi.sweep(10)).isEqualTo(1);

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
    spi.delete(journal);
    setDue(key, 0);
    AtomicBoolean done = new AtomicBoolean();
    tampering.changeAnswers(answer ->
        answer instanceof BatchWriteItemResponse && done.compareAndSet(false, true)
            ? BatchWriteItemResponse.builder()
                .unprocessedItems(batches().getLast().requestItems())
                .build()
            : answer);

    assertThat(spi.sweep(10)).isEqualTo(1);

    assertThat(batches()).hasSize(2);
    assertThat(batches().getFirst().requestItems()).isEqualTo(batches().getLast().requestItems());
  }

  @Test
  void a_journal_that_cannot_be_removed_does_not_hold_up_the_others() {
    for (String name : List.of("a", "b", "c")) {
      JournalRef journal = spi.create(name, LONG);
      append(journal, 1);
      age(journal);
      spi.delete(journal);
      setDue(name, 0);
    }
    AtomicReference<Map<String, List<WriteRequest>>> stuck = new AtomicReference<>();
    tampering.changeAnswers(answer -> {
      if (answer instanceof BatchWriteItemResponse) {
        Map<String, List<WriteRequest>> items = batches().getLast().requestItems();
        stuck.compareAndSet(null, items);
        if (items.equals(stuck.get())) {
          return BatchWriteItemResponse.builder().unprocessedItems(items).build();
        }
      }
      return answer;
    });

    assertThat(spi.sweep(10)).isEqualTo(2);

    assertThat(batches()).hasSize(12);
    assertThat(List.of(due("a"), due("b"), due("c")))
        .filteredOn(due -> due < System.currentTimeMillis() + HOUR / 2)
        .singleElement()
        .satisfies(
            due -> assertThat(due).isCloseTo(System.currentTimeMillis() + 300_000, within(5_000L)));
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

  @Test
  void a_journal_whose_creator_died_halfway_goes() {
    AtomicInteger puts = new AtomicInteger();
    tampering.beforeEach(request -> {
      if (request instanceof PutItemRequest && puts.incrementAndGet() == 2) {
        throw new IllegalStateException("died");
      }
    });
    assertThatException().isThrownBy(() -> spi.create(key, LONG));
    tampering.beforeEach(_ -> {});
    assertThat(items()).hasSize(1);

    sweepEverything(key);

    assertThat(items()).isEmpty();
  }

  /** Otherwise a journal would live again that was deleted before its deadline. */
  @Test
  void what_says_that_a_journal_is_gone_is_removed_last() {
    JournalRef journal = spi.create(key, LONG);
    append(journal, 3);
    spi.delete(journal);
    setDue(key, 0);
    assertThat(spi.sweep(10)).isEqualTo(1);
    setDue(key, 0);
    tampering.beforeEach(request -> {
      if (request instanceof BatchWriteItemRequest batch) {
        assertThat(batch.requestItems().get(table).toString()).doesNotContain(last(journal));
        throw new IllegalStateException("died");
      }
    });

    assertThat(spi.sweep(10)).isZero();

    assertThat(spi.find(key)).isEmpty();
  }

  /** The index follows the table with a delay. */
  @Test
  void a_journal_that_is_not_due_any_more_is_left_alone() {
    spi.delete(spi.create(key, LONG));
    setDue(key, 0);
    AtomicReference<SdkResponse> old = new AtomicReference<>();
    tampering.changeAnswers(answer -> {
      if (answer instanceof QueryResponse response
          && response.items().stream().anyMatch(item -> item.containsKey("shard"))) {
        old.set(answer);
      }
      return answer;
    });
    assertThat(spi.sweep(10)).isEqualTo(1);
    AtomicBoolean done = new AtomicBoolean();
    tampering.changeAnswers(answer ->
        answer instanceof QueryResponse && done.compareAndSet(false, true) ? old.get() : answer);

    assertThat(spi.sweep(10)).isZero();

    assertThat(done).isTrue();
    assertThat(items()).hasSize(3);
  }

  private String last(JournalRef journal) {
    return links(journal).stream()
        .filter(link -> link.get("kind").s().equals("gone"))
        .map(link -> link.get("n").n())
        .findFirst()
        .orElseThrow();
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
