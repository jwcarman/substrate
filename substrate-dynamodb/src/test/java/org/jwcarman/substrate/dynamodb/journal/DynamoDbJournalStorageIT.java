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

import java.net.URI;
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
import java.util.concurrent.locks.LockSupport;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.dynamodb.DynamoDbTestContainer;
import org.jwcarman.substrate.dynamodb.Tampering;
import org.jwcarman.substrate.journal.JournalAlreadyExistsException;
import org.jwcarman.substrate.journal.JournalCompletedException;
import org.jwcarman.substrate.journal.JournalExpiredException;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.SdkResponse;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;

@DisplayNameGeneration(ReplaceUnderscores.class)
class DynamoDbJournalStorageIT {

  private static final Duration LONG = Duration.ofMinutes(10);
  private static final Duration SHORT = Duration.ofSeconds(1);
  private static final String TABLE = "storage";
  private static final DynamoDbClient CLIENT = DynamoDbTestContainer.client();

  private final Tampering tampering = new Tampering();
  private final DynamoDbJournalSpi spi = node(DynamoDbTestContainer.client(tampering));
  private final DynamoDbJournalSpi other = node(CLIENT);
  private final String key = "storage:" + UUID.randomUUID();

  @BeforeAll
  static void createTable() {
    node(CLIENT).createTable();
  }

  private static DynamoDbJournalSpi node(DynamoDbClient client) {
    return new DynamoDbJournalSpi(client, "storage:", TABLE);
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class An_answer_that_is_lost {

    @Test
    void to_an_append_stores_the_entry_once() {
      JournalRef journal = spi.create(key, LONG);
      tampering.loseAnswerTo(PutItemRequest.class);

      String id = append(spi, journal);

      assertThat(tampering.hasLostAnswer()).isTrue();
      assertThat(ids(readAll(spi, journal))).containsExactly(id);
    }

    @Test
    void to_a_create_does_not_make_it_fail() {
      tampering.loseAnswerTo(PutItemRequest.class);

      JournalRef journal = spi.create(key, LONG);

      assertThat(tampering.hasLostAnswer()).isTrue();
      assertThat(other.find(key)).contains(journal);
      assertThat(append(spi, journal)).isNotEmpty();
    }

    @Test
    void to_taking_over_a_name_does_not_make_it_fail() {
      spi.delete(spi.create(key, LONG));
      AtomicInteger puts = new AtomicInteger();
      tampering.beforeEach(request -> {
        // The name is taken, its leftover is stored, and then the name is taken over.
        if (request instanceof PutItemRequest && puts.incrementAndGet() == 3) {
          tampering.loseAnswerTo(PutItemRequest.class);
        }
      });

      JournalRef journal = spi.create(key, LONG);

      assertThat(puts).hasValue(4);
      assertThat(tampering.hasLostAnswer()).isTrue();
      assertThat(other.find(key)).contains(journal);
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Several_nodes {

    @Test
    void that_append_at_once_lose_nothing() throws Exception {
      JournalRef journal = spi.create(key, LONG);
      List<String> ids = new ArrayList<>();
      try (ExecutorService pool = Executors.newFixedThreadPool(8)) {
        List<Future<List<String>>> appended = new ArrayList<>();
        for (int node = 0; node < 4; node++) {
          DynamoDbJournalSpi mine = node(CLIENT);
          for (int thread = 0; thread < 2; thread++) {
            appended.add(
                pool.submit(
                    () -> IntStream.range(0, 50).mapToObj(_ -> append(mine, journal)).toList()));
          }
        }
        for (Future<List<String>> some : appended) {
          ids.addAll(some.get());
        }
      }
      ids.sort(spi.idOrder());

      assertThat(ids(readAll(spi, journal))).isEqualTo(ids).hasSize(400);
      long first = Long.parseLong(ids.getFirst());
      assertThat(ids)
          .isEqualTo(LongStream.range(first, first + 400).mapToObj(Long::toString).toList());
    }

    @Test
    void notice_the_end_of_a_journal_whatever_they_remember() {
      JournalRef journal = spi.create(key, LONG);
      String id = append(spi, journal);

      assertThat(other.delete(journal)).isTrue();

      assertExpired(() -> append(spi, journal));
      assertExpired(() -> spi.readAfter(journal, id));
    }

    /** The links after the remembered one must not be removed while it is remembered. */
    @Test
    void cannot_append_in_the_place_of_what_was_deleted() {
      JournalRef journal = spi.create(key, LONG);
      append(spi, journal);
      for (int i = 0; i < 5; i++) {
        append(other, journal);
      }

      assertThat(other.delete(journal)).isTrue();

      assertExpired(() -> append(spi, journal));
    }

    @Test
    void notice_that_a_journal_was_completed_whatever_they_remember() {
      JournalRef journal = spi.create(key, LONG);
      append(spi, journal);

      other.complete(journal, LONG);

      assertThatExceptionOfType(JournalCompletedException.class)
          .isThrownBy(() -> append(spi, journal));
    }

    @Test
    void ask_again_if_the_deadline_they_remember_has_passed() throws Exception {
      JournalRef journal = spi.create(key, SHORT);
      append(spi, journal);
      Thread.sleep(600);
      append(other, journal);
      Thread.sleep(600);

      assertThat(append(spi, journal)).isNotEmpty();
    }

    /** What took the number is not the newest, so it can't tell that the journal has ended. */
    @Test
    void that_append_slowly_do_not_take_a_live_journal_for_dead() {
      JournalRef journal = spi.create(key, SHORT);
      append(other, journal);
      AtomicBoolean done = new AtomicBoolean();
      tampering.beforeEach(request -> {
        if (request instanceof PutItemRequest && done.compareAndSet(false, true)) {
          sleep(600);
          append(other, journal);
          sleep(600);
        }
      });

      assertThat(append(spi, journal)).isNotEmpty();
      assertThat(done).isTrue();
    }

    @Test
    void that_are_far_behind_do_not_try_every_number() {
      JournalRef journal = spi.create(key, LONG);
      IntStream.range(0, 30).forEach(_ -> append(other, journal));
      tampering.requests().clear();

      append(spi, journal);

      assertThat(tampering.requests()).hasSize(3);
    }

    private void sleep(long millis) {
      LockSupport.parkNanos(Duration.ofMillis(millis).toNanos());
    }

    /** A journal without its first link looks dead, so its name can be taken. */
    @Test
    void take_the_name_of_a_journal_that_is_not_finished() {
      AtomicInteger puts = new AtomicInteger();
      List<JournalRef> created = new ArrayList<>();
      tampering.beforeEach(request -> {
        if (request instanceof PutItemRequest && puts.incrementAndGet() == 2) {
          created.add(other.create(key, LONG));
        }
      });

      assertThatExceptionOfType(JournalAlreadyExistsException.class)
          .isThrownBy(() -> spi.create(key, LONG));

      assertThat(created).hasSize(1);
      assertThat(spi.find(key)).contains(created.getFirst());
    }

    @Test
    void that_create_a_dead_journal_again_agree_on_one() throws Exception {
      for (int round = 0; round < 20; round++) {
        String name = key + round;
        String old = append(spi, spi.create(name, LONG));
        spi.delete(spi.find(name).orElseThrow());
        List<JournalRef> created = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
          List<Future<List<JournalRef>>> creators =
              Stream.of(spi, other, node(CLIENT), node(CLIENT))
                  .map(node -> pool.submit(() -> tryToCreate(node, name)))
                  .toList();
          for (Future<List<JournalRef>> creator : creators) {
            created.addAll(creator.get());
          }
        }

        assertThat(created).hasSize(1);
        String id = append(other, created.getFirst());
        assertThat(ids(readAll(spi, spi.find(name).orElseThrow()))).containsExactly(id);
        assertThat(spi.idOrder().compare(old, id)).isNegative();
      }
    }

    private List<JournalRef> tryToCreate(DynamoDbJournalSpi node, String name) {
      try {
        return List.of(node.create(name, LONG));
      } catch (JournalAlreadyExistsException _) {
        return List.of();
      }
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class An_entry_that_appears_late {

    private final JournalRef journal = spi.create(key, LONG);
    private final List<String> ids = appendMany(10);

    @Test
    void is_not_skipped() {
      hideOnce(ids.get(5));

      assertThat(ids(spi.readAfter(journal, "0"))).isEqualTo(ids);
    }

    @Test
    void is_not_skipped_if_it_is_the_next_one() {
      hideOnce(ids.get(5));

      assertThat(ids(spi.readAfter(journal, ids.get(4)))).isEqualTo(ids.subList(5, 10));
    }

    @Test
    void is_not_skipped_among_the_last() {
      hideOnce(ids.get(5));

      assertThat(ids(spi.readLast(journal, 6))).isEqualTo(ids.subList(4, 10));
    }

    private void hideOnce(String id) {
      AtomicBoolean hidden = new AtomicBoolean();
      tampering.changeAnswers(answer -> {
        if (answer instanceof QueryResponse response && hidden.compareAndSet(false, true)) {
          return without(response, id);
        }
        return answer;
      });
    }

    private SdkResponse without(QueryResponse response, String id) {
      List<Map<String, AttributeValue>> items =
          response.items().stream().filter(item -> !item.get("n").n().equals(id)).toList();
      assertThat(items).hasSize(response.items().size() - 1);
      return response.toBuilder().items(items).build();
    }

    private List<String> appendMany(int count) {
      return IntStream.range(0, count).mapToObj(_ -> append(spi, journal)).toList();
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class A_delete_during_a_read {

    private final JournalRef journal = spi.create(key, LONG);

    @Test
    void never_shows_a_gap() {
      String first = append(spi, journal);
      append(spi, journal);
      append(spi, journal);
      removeDuringNextQuery(Long.parseLong(first) + 1);

      assertExpired(() -> spi.readAfter(journal, "0"));
    }

    @Test
    void never_shows_a_gap_among_the_last() {
      String first = append(spi, journal);
      append(spi, journal);
      append(spi, journal);
      removeDuringNextQuery(Long.parseLong(first) + 1);

      assertExpired(() -> spi.readLast(journal, 10));
    }

    @Test
    void ends_it_after_a_page() {
      for (int i = 0; i < 4; i++) {
        spi.append(journal, new byte[400_000], LONG);
      }
      List<RawJournalEntry> page = spi.readAfter(journal, "0");
      assertThat(page).isNotEmpty().hasSizeLessThan(4);

      other.delete(journal);

      String last = page.getLast().id();
      assertExpired(() -> spi.readAfter(journal, last));
    }

    @Test
    void ends_it_if_there_are_more_pages() {
      for (int i = 0; i < 4; i++) {
        spi.append(journal, new byte[400_000], LONG);
      }
      AtomicBoolean done = new AtomicBoolean();
      tampering.changeAnswers(answer -> {
        if (answer instanceof QueryResponse && done.compareAndSet(false, true)) {
          other.delete(journal);
        }
        return answer;
      });

      assertExpired(() -> spi.readAfter(journal, "0"));
    }

    /** The answer is from before the delete, but lacks an entry as if it had been removed. */
    private void removeDuringNextQuery(long number) {
      AtomicBoolean done = new AtomicBoolean();
      tampering.changeAnswers(answer -> {
        if (answer instanceof QueryResponse response && done.compareAndSet(false, true)) {
          other.delete(journal);
          CLIENT.deleteItem(request ->
              request.tableName(TABLE).key(JournalTable.key("entries:" + journal.token(), number)));
          return response.toBuilder()
              .items(
                  response.items().stream()
                      .filter(item -> !item.get("n").n().equals(Long.toString(number)))
                      .toList())
              .build();
        }
        return answer;
      });
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Large_entries {

    private final JournalRef journal = spi.create(key, LONG);

    @Test
    void fit() {
      List<String> ids =
          IntStream.range(0, 6)
              .mapToObj(_ -> spi.append(journal, new byte[400_000], LONG))
              .toList();

      assertThat(ids(readAll(spi, journal))).isEqualTo(ids);
      assertThat(ids(spi.readLast(journal, 5))).isEqualTo(ids.subList(1, 6));
    }

    @Test
    void are_an_error_if_they_are_too_large() {
      byte[] tooLarge = new byte[410_000];
      assertThatExceptionOfType(DynamoDbException.class)
          .isThrownBy(() -> spi.append(journal, tooLarge, LONG));

      String id = append(spi, journal);
      assertThat(ids(readAll(spi, journal))).containsExactly(id);
    }
  }

  @Test
  void entries_that_have_all_expired_do_not_hide_the_next_one() throws Exception {
    JournalRef journal = spi.create(key, LONG);
    for (int i = 0; i < 4; i++) {
      spi.append(journal, new byte[400_000], Duration.ofMillis(1));
    }
    Thread.sleep(5);
    String id = append(spi, journal);

    assertThat(ids(spi.readAfter(journal, "0"))).containsExactly(id);
    assertThat(ids(spi.readLast(journal, 1))).containsExactly(id);
    assertThat(ids(spi.readLast(journal, 3))).containsExactly(id);
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Costs {

    private final JournalRef journal = spi.create(key, LONG);
    private final String id = append(spi, journal);

    @Test
    void an_idle_read_is_one_query() {
      tampering.requests().clear();

      assertThat(spi.readAfter(journal, id)).isEmpty();

      assertThat(tampering.requests()).hasSize(1).hasOnlyElementsOfType(QueryRequest.class);
    }

    @Test
    void a_delete_does_not_depend_on_the_number_of_entries() {
      IntStream.range(0, 60).forEach(_ -> append(spi, journal));
      tampering.requests().clear();

      spi.delete(journal);

      assertThat(tampering.requests()).hasSize(2);
    }

    @Test
    void an_append_is_one_put() {
      tampering.requests().clear();

      append(spi, journal);

      assertThat(tampering.requests()).hasSize(1).hasOnlyElementsOfType(PutItemRequest.class);
    }
  }

  @Test
  void a_read_from_a_position_after_the_end_still_notices_the_end() {
    JournalRef journal = spi.create(key, LONG);
    append(spi, journal);
    other.delete(journal);

    assertExpired(() -> spi.readAfter(journal, Long.toString(Long.MAX_VALUE)));
  }

  @Test
  void an_idle_reader_notices_the_deadline() throws Exception {
    JournalRef journal = spi.create(key, SHORT);
    String id = append(spi, journal);
    assertThat(spi.readAfter(journal, id)).isEmpty();
    Thread.sleep(SHORT.plusMillis(100));

    assertExpired(() -> spi.readAfter(journal, id));
  }

  @Test
  void a_server_that_is_not_there_is_an_error() {
    DynamoDbClient client =
        DynamoDbClient.builder()
            .endpointOverride(URI.create("http://localhost:1"))
            .credentialsProvider(
                StaticCredentialsProvider.create(AwsBasicCredentials.create("none", "none")))
            .region(Region.US_EAST_1)
            .build();
    DynamoDbJournalSpi lost = node(client);
    JournalRef journal = new JournalRef(key, "token");

    List<ThrowingCallable> operations =
        List.of(
            () -> lost.create(key, LONG),
            () -> lost.find(key),
            () -> append(lost, journal),
            () -> lost.readAfter(journal, "0"),
            () -> lost.readLast(journal, 1),
            () -> lost.complete(journal, LONG),
            () -> lost.isComplete(journal),
            () -> lost.delete(journal));
    assertThat(operations)
        .isNotEmpty()
        .allSatisfy(
            operation -> assertThatExceptionOfType(SdkException.class).isThrownBy(operation));
  }

  private static String append(DynamoDbJournalSpi node, JournalRef journal) {
    return node.append(journal, "entry".getBytes(), LONG);
  }

  private static List<RawJournalEntry> readAll(DynamoDbJournalSpi node, JournalRef journal) {
    List<RawJournalEntry> all = new ArrayList<>();
    List<RawJournalEntry> page = node.readAfter(journal, "0");
    while (!page.isEmpty()) {
      all.addAll(page);
      page = node.readAfter(journal, page.getLast().id());
    }
    return all;
  }

  private static List<String> ids(List<RawJournalEntry> entries) {
    return entries.stream().map(RawJournalEntry::id).toList();
  }

  private static void assertExpired(ThrowingCallable operation) {
    assertThatExceptionOfType(JournalExpiredException.class).isThrownBy(operation);
  }
}
