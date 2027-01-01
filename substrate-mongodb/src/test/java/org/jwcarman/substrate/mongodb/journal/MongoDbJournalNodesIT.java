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
package org.jwcarman.substrate.mongodb.journal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.awaitility.Awaitility.await;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.awaitility.core.ConditionFactory;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.journal.JournalCompletedException;
import org.springframework.dao.DataAccessException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * A replica set with three members, whose primary dies. They run in one container, on ports that
 * are the same inside and outside, so that the driver finds them where they say they are.
 */
@DisplayNameGeneration(ReplaceUnderscores.class)
class MongoDbJournalNodesIT {

  private static final Duration LONG = Duration.ofMinutes(10);
  private static final DockerImageName IMAGE = DockerImageName.parse("mongo:7");

  private static final List<Integer> ports = freePorts(3);

  private static GenericContainer<?> members;
  private static MongoClient client;
  private static MongoDbJournalSpi spi;

  private JournalRef journal;
  private static int killed;

  @BeforeAll
  static void start() {
    members =
        new GenericContainer<>(IMAGE)
            .withCreateContainerCmdModifier(command -> command.withEntrypoint("sleep", "infinity"));
    members.setPortBindings(ports.stream().map(port -> port + ":" + port).toList());
    members.start();
    ports.forEach(MongoDbJournalNodesIT::startMember);
    String list =
        ports.stream()
            .map(port -> "{_id:%d,host:'localhost:%d'}".formatted(port, port))
            .collect(Collectors.joining(","));
    run(
        "mongosh",
        "--quiet",
        "--port",
        "" + ports.getFirst(),
        "--eval",
        "rs.initiate({_id:'nodes',members:[" + list + "]})");

    String hosts = ports.stream().map(port -> "localhost:" + port).collect(Collectors.joining(","));
    client = MongoClients.create("mongodb://" + hosts + "/?replicaSet=nodes");
    spi = new MongoDbJournalSpi(new MongoTemplate(client, "nodes"), "nodes:", "journals");
    spi.ensureIndexes();
  }

  @AfterAll
  static void stop() {
    client.close();
    members.stop();
  }

  @BeforeEach
  void create() {
    electing().until(MongoDbJournalNodesIT::allMembersAreUp);
    journal = spi.create("nodes:" + UUID.randomUUID(), LONG);
  }

  @AfterEach
  void start_the_killed_member_again() {
    startMember(killed);
  }

  @Test
  void nothing_is_lost_when_the_primary_dies() throws Exception {
    Map<String, String> confirmed = new ConcurrentHashMap<>();
    AtomicBoolean done = new AtomicBoolean();
    AtomicBoolean allWritten = new AtomicBoolean();
    try (ExecutorService pool = Executors.newCachedThreadPool()) {
      List<Future<?>> writers = new ArrayList<>();
      for (int i = 0; i < 8; i++) {
        int writer = i;
        writers.add(pool.submit(() -> appendUntil(done, writer, confirmed)));
      }
      Future<List<RawJournalEntry>> followed = pool.submit(() -> follow(allWritten));

      await().until(() -> confirmed.size() > 500);
      killPrimary();
      int before = confirmed.size();
      await().atMost(Duration.ofSeconds(60)).until(() -> confirmed.size() > before + 500);
      done.set(true);
      for (Future<?> writer : writers) {
        writer.get();
      }
      allWritten.set(true);

      Map<String, String> stored = byId(readAll());
      assertThat(stored).containsAllEntriesOf(confirmed);
      assertThat(stored.values()).doesNotHaveDuplicates();
      List<RawJournalEntry> read = followed.get();
      assertThat(stored.keySet()).as("skipped by the reader").isSubsetOf(byId(read).keySet());
      assertThat(read).isEqualTo(readAll());
    }
  }

  @Test
  void a_journal_is_the_same_on_the_new_primary() {
    for (int i = 0; i < 100; i++) {
      spi.append(journal, bytes("entry " + i), LONG);
    }
    JournalRef active = spi.create(journal.key() + "-active", LONG);
    String id = spi.append(active, bytes("before"), LONG);
    spi.complete(journal, LONG);
    List<RawJournalEntry> before = readAll();

    killPrimary();

    assertThat(readAll()).isEqualTo(before).hasSize(100);
    assertThat(spi.isComplete(journal)).isTrue();
    assertThatExceptionOfType(JournalCompletedException.class)
        .isThrownBy(() -> spi.append(journal, bytes("late"), LONG));
    assertThat(spi.append(active, bytes("after"), LONG))
        .satisfies(next -> assertThat(spi.idOrder().compare(next, id)).isPositive());
  }

  /** An append may fail while there is no primary. Then it isn't known whether it was stored. */
  private void appendUntil(AtomicBoolean done, int writer, Map<String, String> confirmed) {
    for (int i = 0; !done.get(); i++) {
      String value = writer + "-" + i;
      try {
        confirmed.put(spi.append(journal, bytes(value), LONG), value);
      } catch (DataAccessException _) {
        // the next one, with another value
      }
    }
  }

  /** Reads what is new until a page that was asked for after the last write is empty. */
  private List<RawJournalEntry> follow(AtomicBoolean allWritten) {
    List<RawJournalEntry> all = new ArrayList<>();
    String position = "0";
    boolean finished = false;
    while (!finished) {
      boolean last = allWritten.get();
      try {
        List<RawJournalEntry> page = spi.readAfter(journal, position);
        all.addAll(page);
        position = page.isEmpty() ? position : page.getLast().id();
        finished = last && page.isEmpty();
      } catch (DataAccessException _) {
        // there is no primary; the same page again
      }
    }
    return all;
  }

  private List<RawJournalEntry> readAll() {
    return readAfter("0");
  }

  private List<RawJournalEntry> readAfter(String position) {
    List<RawJournalEntry> all = new ArrayList<>();
    List<RawJournalEntry> page = spi.readAfter(journal, position);
    while (!page.isEmpty()) {
      all.addAll(page);
      page = spi.readAfter(journal, page.getLast().id());
    }
    return all;
  }

  private static Map<String, String> byId(List<RawJournalEntry> entries) {
    return entries.stream()
        .collect(
            Collectors.toMap(
                RawJournalEntry::id, entry -> new String(entry.data(), StandardCharsets.UTF_8)));
  }

  private static byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  private static void killPrimary() {
    int primary = primary().orElseThrow();
    killed = primary;
    run("pkill", "-9", "-f", "--", "--port " + primary + " ");
    electing().until(() -> primary().filter(p -> p != primary).isPresent());
  }

  /** Waits for a primary. Until there is one, asking for the members' state can fail. */
  private static ConditionFactory electing() {
    return await().atMost(Duration.ofSeconds(60)).ignoreExceptions();
  }

  private static Optional<Integer> primary() {
    return members(member -> "PRIMARY".equals(member.getString("stateStr"))).stream()
        .map(member -> member.getInteger("_id"))
        .findFirst();
  }

  private static boolean allMembersAreUp() {
    return members(member -> member.getString("stateStr").matches("PRIMARY|SECONDARY")).size()
            == ports.size()
        && primary().isPresent();
  }

  private static List<Document> members(Function<Document, Boolean> which) {
    return client
        .getDatabase("admin")
        .runCommand(new Document("replSetGetStatus", 1))
        .getList("members", Document.class)
        .stream()
        .filter(which::apply)
        .toList();
  }

  private static void startMember(int port) {
    String data = "/data/" + port;
    run("mkdir", "-p", data);
    run(
        "mongod",
        "--port",
        "" + port,
        "--dbpath",
        data,
        "--bind_ip_all",
        "--fork",
        "--logpath",
        data + ".log",
        "--wiredTigerCacheSizeGB",
        "0.25",
        "--replSet",
        "nodes");
  }

  private static void run(String... command) {
    try {
      var result = members.execInContainer(command);
      assertThat(result.getExitCode()).as(result.toString()).isZero();
    } catch (IOException e) {
      throw new IllegalStateException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private static List<Integer> freePorts(int count) {
    List<ServerSocket> sockets = new ArrayList<>();
    try {
      for (int i = 0; i < count; i++) {
        sockets.add(new ServerSocket(0, 1, InetAddress.getLoopbackAddress()));
      }
      List<Integer> free = sockets.stream().map(ServerSocket::getLocalPort).toList();
      for (ServerSocket socket : sockets) {
        socket.close();
      }
      return free;
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }
}
