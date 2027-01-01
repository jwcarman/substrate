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
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.awaitility.Awaitility.await;

import com.hazelcast.cluster.Member;
import com.hazelcast.core.HazelcastInstance;
import com.hazelcast.core.HazelcastInstanceNotActiveException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.hazelcast.TestCluster;

/** Journals in a cluster of several members, with a client, and without Hazelcast. */
@DisplayNameGeneration(ReplaceUnderscores.class)
class HazelcastJournalNodesIT {

  private static final Duration LONG = Duration.ofHours(1);
  private static final byte[] DATA = {1};

  private final TestCluster cluster = new TestCluster();

  @AfterEach
  void stop() {
    cluster.close();
  }

  private static HazelcastJournalSpi node(HazelcastInstance hazelcast) {
    JournalMap.configure(hazelcast, "journals");
    return new HazelcastJournalSpi(hazelcast, "nodes:", "journals", 10_000_000);
  }

  private static void awaitBackups(HazelcastInstance member) {
    await()
        .atMost(Duration.ofSeconds(30))
        .until(() -> member.getPartitionService().isClusterSafe());
  }

  /** A key of a journal that will belong to a certain member. */
  private static String keyOwnedBy(HazelcastInstance owner) {
    return Stream.generate(() -> UUID.randomUUID().toString())
        .filter(key -> ownerOf(owner, key).localMember())
        .findFirst()
        .orElseThrow();
  }

  private static Member ownerOf(HazelcastInstance member, String key) {
    return member.getPartitionService().getPartition(key).getOwner();
  }

  private static List<RawJournalEntry> readAll(HazelcastJournalSpi node, JournalRef journal) {
    return Stream.iterate(
            node.readAfter(journal, "0"),
            page -> !page.isEmpty(),
            page -> node.readAfter(journal, page.getLast().id()))
        .flatMap(List::stream)
        .toList();
  }

  @Test
  void appends_from_two_members_are_read_in_order() {
    HazelcastJournalSpi one = node(cluster.member());
    HazelcastJournalSpi two = node(cluster.member());
    HazelcastJournalSpi reader = node(cluster.member());
    JournalRef journal = one.create("shared", LONG);
    List<CompletableFuture<List<String>>> writers;
    List<String> read = new ArrayList<>();
    try (ExecutorService threads = Executors.newFixedThreadPool(8)) {
      writers =
          IntStream.range(0, 8)
              .mapToObj(writer ->
                  CompletableFuture.supplyAsync(
                      () -> appendMany(writer % 2 == 0 ? one : two, journal), threads))
              .toList();
      String position = "0";
      while (true) {
        boolean finished = writers.stream().allMatch(CompletableFuture::isDone);
        List<RawJournalEntry> page = reader.readAfter(journal, position);
        if (page.isEmpty() && finished) {
          break;
        }
        page.forEach(entry -> read.add(entry.id()));
        position = read.isEmpty() ? position : read.getLast();
      }
    }

    assertThat(read)
        .isSortedAccordingTo(reader.idOrder())
        .doesNotHaveDuplicates()
        .containsExactlyInAnyOrderElementsOf(
            writers.stream().map(CompletableFuture::join).flatMap(List::stream).toList());
  }

  private static List<String> appendMany(HazelcastJournalSpi node, JournalRef journal) {
    return IntStream.range(0, 2_000).mapToObj(_ -> node.append(journal, DATA, LONG)).toList();
  }

  @Test
  void nothing_is_lost_when_a_member_dies() throws InterruptedException {
    HazelcastInstance survivor = cluster.member();
    HazelcastJournalSpi node = node(survivor);
    HazelcastInstance owner = cluster.member();
    List<HazelcastJournalSpi> nodes = List.of(node, node(cluster.member()), node(cluster.member()));
    awaitBackups(survivor);
    JournalRef journal = node.create(keyOwnedBy(owner), LONG);
    AtomicBoolean stop = new AtomicBoolean();
    Map<String, String> confirmed = new HashMap<>();

    try (ExecutorService threads = Executors.newFixedThreadPool(36)) {
      List<CompletableFuture<Map<String, String>>> writers =
          IntStream.range(0, 36)
              .mapToObj(writer ->
                  CompletableFuture.supplyAsync(
                      () -> appendUntil(stop, nodes.get(writer % 3), journal, "writer-" + writer),
                      threads))
              .toList();
      Thread.sleep(500);
      owner.getLifecycleService().terminate();
      Thread.sleep(1_000);
      stop.set(true);
      writers.forEach(writer -> confirmed.putAll(writer.join()));
    }

    List<RawJournalEntry> stored = readAll(node, journal);
    Map<String, String> storedIds = new HashMap<>();
    stored.forEach(
        entry -> storedIds.put(new String(entry.data(), StandardCharsets.UTF_8), entry.id()));
    assertThat(storedIds).isEqualTo(confirmed);
    assertThat(stored).hasSameSizeAs(storedIds.keySet());
  }

  /** Returns the IDs of the entries, which are all different. */
  private static Map<String, String> appendUntil(
      AtomicBoolean stop, HazelcastJournalSpi node, JournalRef journal, String writer) {
    Map<String, String> ids = new HashMap<>();
    while (!stop.get()) {
      String data = writer + ":" + ids.size();
      ids.put(data, node.append(journal, data.getBytes(StandardCharsets.UTF_8), LONG));
    }
    return ids;
  }

  @Test
  void a_backup_has_the_same_journal() {
    HazelcastInstance survivor = cluster.member();
    HazelcastJournalSpi node = node(survivor);
    HazelcastInstance owner = cluster.member();
    awaitBackups(survivor);
    JournalRef open = node.create(keyOwnedBy(owner), LONG);
    JournalRef completed = node.create(keyOwnedBy(owner), LONG);
    JournalRef deleted = node.create(keyOwnedBy(owner), LONG);
    IntStream.range(0, 2_000).forEach(_ -> node.append(open, DATA, LONG));
    node.append(completed, DATA, LONG);
    node.complete(completed, Duration.ofSeconds(3));
    long completedAt = System.nanoTime();
    String lastOfDeleted = node.append(deleted, DATA, LONG);
    node.delete(deleted);
    List<RawJournalEntry> entries = readAll(node, open);

    owner.getLifecycleService().terminate();

    assertThat(readAll(node, open)).hasSize(2_000).isEqualTo(entries);
    assertThat(node.find(open.key())).contains(open);
    assertThat(node.isComplete(open)).isFalse();
    assertThat(node.isComplete(completed)).isTrue();
    assertThat(node.find(deleted.key())).isEmpty();
    JournalRef next = node.create(deleted.key(), LONG);
    assertThat(Long.parseLong(next.token())).isGreaterThan(Long.parseLong(lastOfDeleted));
    await().until(() -> node.find(completed.key()).isEmpty());
    assertThat(Duration.ofNanos(System.nanoTime() - completedAt))
        .isBetween(Duration.ofMillis(2_900), Duration.ofMillis(3_500));
  }

  @Test
  void a_client_can_use_journals() {
    HazelcastJournalSpi member = node(cluster.member());
    HazelcastJournalSpi client = node(cluster.client());

    JournalRef journal = client.create("of-a-client", LONG);
    String first = client.append(journal, DATA, LONG);
    String second = member.append(journal, DATA, LONG);

    assertThat(client.find("of-a-client")).contains(journal);
    assertThat(client.readAfter(journal, first))
        .extracting(RawJournalEntry::id)
        .containsExactly(second);
    assertThat(client.readLast(journal, 5))
        .extracting(RawJournalEntry::id)
        .containsExactly(first, second);
    client.complete(journal, LONG);
    assertThat(client.isComplete(journal)).isTrue();
    assertThat(client.delete(journal)).isTrue();
    assertThat(member.find("of-a-client")).isEmpty();
  }

  @Test
  void a_stopped_instance_is_an_error() {
    HazelcastInstance hazelcast = cluster.member();
    HazelcastJournalSpi node = node(hazelcast);
    JournalRef journal = node.create("stopped", LONG);
    hazelcast.shutdown();

    List<Runnable> operations =
        List.of(
            () -> node.find("stopped"),
            () -> node.create("another", LONG),
            () -> node.append(journal, DATA, LONG),
            () -> node.readAfter(journal, "0"),
            () -> node.readLast(journal, 1),
            () -> node.isComplete(journal),
            () -> node.complete(journal, LONG),
            () -> node.delete(journal));

    assertThat(operations)
        .isNotEmpty()
        .allSatisfy(operation ->
            assertThatExceptionOfType(HazelcastInstanceNotActiveException.class)
                .isThrownBy(operation::run));
  }
}
