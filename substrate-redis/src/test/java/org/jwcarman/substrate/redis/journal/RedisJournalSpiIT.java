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
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.codec.StringCodec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.codec.Codec;
import org.jwcarman.substrate.BlockingSubscription;
import org.jwcarman.substrate.NextResult;
import org.jwcarman.substrate.core.journal.DefaultJournal;
import org.jwcarman.substrate.core.journal.JournalContext;
import org.jwcarman.substrate.core.journal.JournalLimits;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.core.lifecycle.ShutdownCoordinator;
import org.jwcarman.substrate.core.notifier.Notifier;
import org.jwcarman.substrate.core.transform.PayloadTransformer;
import org.jwcarman.substrate.journal.JournalEntry;
import org.jwcarman.substrate.redis.RedisTestContainer;

class RedisJournalSpiIT {

  private RedisClient client;
  private RedisJournalSpi journal;
  private RedisCommands<String, String> commands;

  @BeforeEach
  void setUp() {
    client =
        RedisClient.create(
            RedisURI.builder()
                .withHost(RedisTestContainer.INSTANCE.getHost())
                .withPort(RedisTestContainer.INSTANCE.getFirstMappedPort())
                .build());
    StatefulRedisConnection<String, String> connection = client.connect(StringCodec.UTF8);
    commands = connection.sync();
    commands.flushall();
    journal = new RedisJournalSpi(commands, "substrate:journal:", 100_000, Duration.ofHours(1));
  }

  @AfterEach
  void tearDown() {
    if (client != null) {
      client.shutdown();
    }
  }

  @Test
  void appendAndReadAfterFullLifecycle() {
    String key = journal.journalKey("test-stream");
    String id1 =
        journal.append(
            JournalRef.untold(key), "first".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    String id2 =
        journal.append(
            JournalRef.untold(key), "second".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    String id3 =
        journal.append(
            JournalRef.untold(key), "third".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    List<RawJournalEntry> entries = journal.readAfter(JournalRef.untold(key), id1);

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
    journal.append(
        JournalRef.untold(key), "a".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.append(
        JournalRef.untold(key), "b".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.append(
        JournalRef.untold(key), "c".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    List<RawJournalEntry> entries = journal.readLast(JournalRef.untold(key), 2);

    assertThat(entries).hasSize(2);
    assertThat(new String(entries.get(0).data(), StandardCharsets.UTF_8)).isEqualTo("b");
    assertThat(new String(entries.get(1).data(), StandardCharsets.UTF_8)).isEqualTo("c");
  }

  @Test
  void readAfterReturnsEmptyForNonexistentStream() {
    List<RawJournalEntry> entries = journal.readAfter(JournalRef.untold("nonexistent:key"), "0-0");
    assertThat(entries).isEmpty();
  }

  @Test
  void deleteRemovesStream() {
    String key = journal.journalKey("delete-test");
    journal.append(
        JournalRef.untold(key), "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.delete(JournalRef.untold(key));

    List<RawJournalEntry> entries = journal.readAfter(JournalRef.untold(key), "0-0");
    assertThat(entries).isEmpty();
  }

  @Test
  void completeAndDeleteRemovesCompletionFlag() {
    String key = journal.journalKey("complete-test");
    journal.append(
        JournalRef.untold(key), "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.complete(JournalRef.untold(key), Duration.ofHours(1));

    assertThat(commands.get(key + ":completed")).isEqualTo("true");

    journal.delete(JournalRef.untold(key));

    assertThat(commands.get(key + ":completed")).isNull();
  }

  @Test
  void appendWithCustomTtlSetsExpiration() {
    String key = journal.journalKey("ttl-test");
    journal.append(
        JournalRef.untold(key), "data".getBytes(StandardCharsets.UTF_8), Duration.ofMinutes(10));

    Long ttl = commands.ttl(key);
    assertThat(ttl).isGreaterThan(0).isLessThanOrEqualTo(600);
  }

  @Test
  void existsReturnsFalseForNeverCreatedKey() {
    assertThat(journal.find(journal.journalKey("never-created"))).isEmpty();
  }

  @Test
  void existsReturnsTrueForCreatedKey() {
    String key = journal.journalKey("exists-test");
    journal.append(
        JournalRef.untold(key), "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    assertThat(journal.find(key)).isPresent();
  }

  @Test
  void journalKeyUsesConfiguredPrefix() {
    assertThat(journal.journalKey("my-stream")).isEqualTo("substrate:journal:my-stream");
  }

  @Test
  void a_subscriber_far_behind_gets_every_entry_of_a_completed_journal() {
    String key = journal.journalKey("far-behind-" + System.nanoTime());
    JournalContext context =
        new JournalContext(
            journal,
            PayloadTransformer.IDENTITY,
            mock(Notifier.class, RETURNS_DEEP_STUBS),
            JournalLimits.defaults(),
            new ShutdownCoordinator());
    DefaultJournal<String> handle =
        new DefaultJournal<>(context, JournalRef.untold(key), UTF_8_STRINGS);
    String first = handle.append("first", Duration.ofHours(1));
    List<String> expected = IntStream.range(0, 350).mapToObj(i -> "entry-" + i).toList();
    expected.forEach(entry -> handle.append(entry, Duration.ofHours(1)));
    handle.complete(Duration.ofHours(1));

    List<String> received = new ArrayList<>();
    try (BlockingSubscription<JournalEntry<String>> sub = handle.subscribeAfter(first)) {
      while (sub.next(Duration.ofSeconds(5))
          instanceof NextResult.Value<JournalEntry<String>>(var entry)) {
        received.add(entry.data());
      }
    }

    assertThat(received).containsExactlyElementsOf(expected);
  }

  private static final Codec<String> UTF_8_STRINGS =
      new Codec<>() {
        @Override
        public byte[] encode(String value) {
          return value.getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public String decode(byte[] bytes) {
          return new String(bytes, StandardCharsets.UTF_8);
        }
      };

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
  }
}
