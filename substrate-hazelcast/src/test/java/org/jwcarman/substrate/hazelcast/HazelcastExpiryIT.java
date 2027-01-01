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
package org.jwcarman.substrate.hazelcast;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.hazelcast.core.HazelcastInstance;
import java.time.Duration;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;
import org.jwcarman.substrate.core.atom.CasResult;
import org.jwcarman.substrate.hazelcast.atom.HazelcastAtomSpi;
import org.jwcarman.substrate.hazelcast.mailbox.HazelcastMailboxSpi;

/** When atoms and mailboxes expire. Hazelcast itself counts in whole seconds. */
@DisplayNameGeneration(ReplaceUnderscores.class)
class HazelcastExpiryIT {

  private static final Duration LONG = Duration.ofMinutes(5);
  private static final Duration TTL = Duration.ofMillis(1_300);
  private static final byte[] VALUE = {1};

  private static TestCluster cluster;
  private static HazelcastInstance hazelcast;

  private HazelcastAtomSpi atoms;
  private HazelcastMailboxSpi mailboxes;
  private String key;

  @BeforeAll
  static void start() {
    cluster = new TestCluster();
    hazelcast = cluster.member();
  }

  @AfterAll
  static void stop() {
    cluster.close();
  }

  @BeforeEach
  void set_up(TestInfo test) {
    atoms = new HazelcastAtomSpi(hazelcast, "a:", "atoms");
    mailboxes = new HazelcastMailboxSpi(hazelcast, "m:", "mailboxes");
    key = test.getDisplayName() + System.nanoTime();
  }

  /** Runs a write, and checks that its TTL ends neither early nor much too late. */
  private void assertLivesForItsTtl(String map, Runnable write) {
    long before = System.currentTimeMillis();
    write.run();
    long after = System.currentTimeMillis();

    assertThat(hazelcast.getMap(map).getEntryView(key).getExpirationTime())
        .isBetween(before + TTL.toMillis(), after + TTL.toMillis() + 2_000);
  }

  @RepeatedTest(3)
  void a_created_atom() {
    assertLivesForItsTtl("atoms", () -> atoms.create(key, VALUE, "one", TTL));
  }

  @RepeatedTest(3)
  void an_atom_that_was_set() {
    atoms.create(key, VALUE, "one", LONG);
    assertLivesForItsTtl("atoms", () -> assertThat(atoms.set(key, VALUE, "two", TTL)).isTrue());
  }

  @RepeatedTest(3)
  void an_atom_that_was_compared_and_set() {
    atoms.create(key, VALUE, "one", LONG);
    assertLivesForItsTtl(
        "atoms",
        () ->
            assertThat(atoms.compareAndSet(key, "one", VALUE, "two", TTL))
                .isEqualTo(CasResult.COMMITTED));
  }

  @RepeatedTest(3)
  void an_atom_that_was_touched() {
    atoms.create(key, VALUE, "one", LONG);
    assertLivesForItsTtl("atoms", () -> assertThat(atoms.touch(key, TTL)).isTrue());
  }

  @RepeatedTest(3)
  void a_mailbox() {
    assertLivesForItsTtl("mailboxes", () -> mailboxes.create(key, TTL));
  }

  @Test
  void a_delivery_does_not_change_when_a_mailbox_ends() {
    mailboxes.create(key, TTL);
    long end = hazelcast.getMap("mailboxes").getEntryView(key).getExpirationTime();

    mailboxes.deliver(key, VALUE);

    assertThat(hazelcast.getMap("mailboxes").getEntryView(key).getExpirationTime()).isEqualTo(end);
    assertThat(mailboxes.get(key)).contains(VALUE);
    await().atMost(Duration.ofSeconds(8)).until(() -> !mailboxes.exists(key));
  }

  @RepeatedTest(3)
  void a_mailbox_is_not_gone_before_its_time() {
    long before = System.currentTimeMillis();
    mailboxes.create(key, TTL);

    await()
        .atMost(Duration.ofSeconds(8))
        .pollInterval(Duration.ofMillis(20))
        .until(() -> !mailboxes.exists(key));

    assertThat(System.currentTimeMillis()).isGreaterThanOrEqualTo(before + TTL.toMillis());
  }

  @Test
  void a_delivered_mailbox_ends_on_time_after_its_member_died() {
    try (TestCluster two = new TestCluster()) {
      HazelcastInstance owner = two.member();
      HazelcastInstance survivor = two.member();
      var node = new HazelcastMailboxSpi(survivor, "m:", "mailboxes");
      await()
          .atMost(Duration.ofSeconds(30))
          .until(() -> survivor.getPartitionService().isClusterSafe());
      String owned =
          IntStream.iterate(0, i -> i + 1)
              .mapToObj(i -> key + i)
              .filter(
                  each -> owner.getPartitionService().getPartition(each).getOwner().localMember())
              .findFirst()
              .orElseThrow();
      node.create(owned, Duration.ofSeconds(6));
      node.deliver(owned, VALUE);

      owner.getLifecycleService().terminate();

      assertThat(node.get(owned)).contains(VALUE);
      await().atMost(Duration.ofSeconds(15)).until(() -> !node.exists(owned));
    }
  }
}
