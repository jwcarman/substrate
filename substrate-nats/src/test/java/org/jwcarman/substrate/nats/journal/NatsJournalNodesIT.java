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
package org.jwcarman.substrate.nats.journal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import io.nats.client.Connection;
import io.nats.client.Nats;
import io.nats.client.Options;
import io.nats.client.impl.SocketDataPort;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.nats.NatsTestContainer;

/** Journals used by several nodes, each with a connection of its own, and by one without NATS. */
@DisplayNameGeneration(ReplaceUnderscores.class)
class NatsJournalNodesIT {

  private static final Duration LONG = Duration.ofHours(1);

  private final List<Connection> connections = new ArrayList<>();
  private final String key = "nodes-" + UUID.randomUUID();

  @AfterEach
  void disconnect() throws InterruptedException {
    for (Connection connection : connections) {
      connection.close();
    }
  }

  @Test
  void appends_from_two_nodes_are_read_in_order() throws Exception {
    NatsJournalSpi one = node(connect());
    NatsJournalSpi two = node(connect());
    NatsJournalSpi reader = node(connect());
    JournalRef journal = one.create(key, LONG);
    List<CompletableFuture<List<String>>> writers;
    List<String> read = new ArrayList<>();
    try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
      writers =
          IntStream.range(0, 8)
              .mapToObj(writer ->
                  CompletableFuture.supplyAsync(
                      () -> appendMany(writer % 2 == 0 ? one : two, journal), threads))
              .toList();
      String position = "0";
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

    assertThat(read)
        .isSortedAccordingTo(reader.idOrder())
        .doesNotHaveDuplicates()
        .containsExactlyInAnyOrderElementsOf(
            writers.stream().map(CompletableFuture::join).flatMap(List::stream).toList());
  }

  @Test
  void a_closed_connection_is_an_error() throws Exception {
    Connection closing = connect();
    NatsJournalSpi node = node(closing);
    JournalRef journal = node.create(key, LONG);
    append(node, journal);

    closing.close();

    assertEverythingFails(node, journal);
  }

  @Test
  void a_nats_that_does_not_answer_is_an_error() throws Exception {
    Connection impatient =
        Nats.connect(
            Options.builder()
                .server(NatsTestContainer.INSTANCE.url())
                .connectionTimeout(Duration.ofMillis(300))
                .dataPortType(LosingDataPort.class.getName())
                .build());
    connections.add(impatient);
    NatsJournalSpi node = node(impatient);
    JournalRef journal = node.create(key, LONG);
    append(node, journal);

    LosingDataPort.LOSING.set(true);
    try {
      assertEverythingFails(node, journal);
    } finally {
      LosingDataPort.LOSING.set(false);
    }

    String id = append(node, journal);
    assertThat(node.readLast(journal, 1)).extracting(RawJournalEntry::id).containsExactly(id);
  }

  /** While it loses what is sent, NATS never answers. */
  public static class LosingDataPort extends SocketDataPort {

    private static final AtomicBoolean LOSING = new AtomicBoolean();

    @Override
    public void write(byte[] src, int toWrite) throws IOException {
      if (!LOSING.get()) {
        super.write(src, toWrite);
      }
    }
  }

  private static void assertEverythingFails(NatsJournalSpi node, JournalRef journal) {
    String key = journal.key();
    JournalRef other = new JournalRef(key + "-other", "1");
    List<Runnable> operations =
        List.of(
            () -> node.find(key),
            () -> node.create(other.key(), LONG),
            () -> append(node, journal),
            () -> node.readAfter(journal, "0"),
            () -> node.readLast(journal, 1),
            () -> node.isComplete(journal),
            () -> node.complete(other, LONG),
            () -> node.delete(other),
            () -> node.sweep(10));

    assertThat(operations)
        .isNotEmpty()
        .allSatisfy(operation ->
            assertThatExceptionOfType(RuntimeException.class)
                .isThrownBy(operation::run)
                .isInstanceOfAny(UncheckedIOException.class, IllegalStateException.class));
  }

  private static List<String> appendMany(NatsJournalSpi node, JournalRef journal) {
    return IntStream.range(0, 500).mapToObj(_ -> append(node, journal)).toList();
  }

  private static String append(NatsJournalSpi node, JournalRef journal) {
    return node.append(journal, new byte[] {1}, LONG);
  }

  private Connection connect() throws Exception {
    Connection connection = NatsTestContainer.connect();
    connections.add(connection);
    return connection;
  }

  private static NatsJournalSpi node(Connection connection) {
    return new NatsJournalSpi(connection, "nodes:", "nodes", 100_000, Duration.ofSeconds(2), 100);
  }
}
