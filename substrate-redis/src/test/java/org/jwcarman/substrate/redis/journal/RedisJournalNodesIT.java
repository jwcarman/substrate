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
package org.jwcarman.substrate.redis.journal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.awaitility.Awaitility.await;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.redis.RedisTestContainer;

/** Journals used by several nodes, each with a connection of its own, and by one that waits. */
@DisplayNameGeneration(ReplaceUnderscores.class)
class RedisJournalNodesIT {

  private static final Duration LONG = Duration.ofHours(1);

  private static RedisClient client;

  private final RedisJournalSpi one = node(Duration.ofSeconds(10));
  private final RedisJournalSpi two = node(Duration.ofSeconds(10));
  private final JournalRef journal = one.create("nodes:" + UUID.randomUUID(), LONG);

  @BeforeAll
  static void connect() {
    client = RedisTestContainer.client();
  }

  @AfterAll
  static void disconnect() {
    client.shutdown();
  }

  @Test
  void appends_from_two_nodes_are_read_in_order() {
    RedisJournalSpi reader = node(Duration.ofSeconds(10));
    List<CompletableFuture<List<String>>> writers;
    List<String> read = new ArrayList<>();
    try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
      writers =
          IntStream.range(0, 8)
              .mapToObj(writer ->
                  CompletableFuture.supplyAsync(
                      () -> appendMany(writer % 2 == 0 ? one : two), threads))
              .toList();
      String position = "0-0";
      while (true) {
        boolean finished = writers.stream().allMatch(CompletableFuture::isDone);
        List<RawJournalEntry> batch = reader.readAfter(journal, position);
        if (batch.isEmpty() && finished) {
          break;
        }
        batch.forEach(entry -> read.add(entry.id()));
        position = read.isEmpty() ? position : read.getLast();
      }
    }

    assertThat(read).isSortedAccordingTo(reader.idOrder()).doesNotHaveDuplicates();
    assertThat(read)
        .containsExactlyInAnyOrderElementsOf(
            writers.stream().map(CompletableFuture::join).flatMap(List::stream).toList());
  }

  @Test
  void a_redis_that_does_not_answer_is_an_error() {
    append(one);
    RedisJournalSpi impatient = node(Duration.ofMillis(100));
    String key = journal.key();
    String otherKey = key + ":other";
    JournalRef other = new JournalRef(otherKey, "none");

    client.connect().sync().clientPause(2_000);

    assertFails(() -> impatient.find(key));
    assertFails(() -> impatient.create(otherKey, LONG));
    assertFails(() -> append(impatient));
    assertFails(() -> impatient.readAfter(journal, "0-0"));
    assertFails(() -> impatient.readLast(journal, 1));
    assertFails(() -> impatient.isComplete(journal));
    assertFails(() -> impatient.complete(journal, LONG));
    assertFails(() -> impatient.delete(other));
    await().ignoreExceptions().until(() -> !impatient.readLast(journal, 10).isEmpty());
  }

  private static void assertFails(ThrowingCallable operation) {
    assertThatExceptionOfType(RedisException.class).isThrownBy(operation);
  }

  private List<String> appendMany(RedisJournalSpi node) {
    return IntStream.range(0, 500).mapToObj(_ -> append(node)).toList();
  }

  private String append(RedisJournalSpi node) {
    return node.append(journal, new byte[] {1}, LONG);
  }

  private static RedisJournalSpi node(Duration timeout) {
    var connection = client.connect();
    connection.setTimeout(timeout);
    return new RedisJournalSpi(connection.sync(), "nodes:", 100_000);
  }
}
