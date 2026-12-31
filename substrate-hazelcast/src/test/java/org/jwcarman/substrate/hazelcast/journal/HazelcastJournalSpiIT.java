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
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.IntStream;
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
import org.jwcarman.substrate.hazelcast.AbstractHazelcastIT;
import org.jwcarman.substrate.journal.JournalEntry;
import tools.jackson.databind.ObjectMapper;

class HazelcastJournalSpiIT extends AbstractHazelcastIT {

  private HazelcastJournalSpi journal;
  private final ObjectMapper objectMapper = new ObjectMapper();

  @BeforeEach
  void setUp() {
    journal = new HazelcastJournalSpi(hazelcast, objectMapper, "substrate:journal:", 1000);
  }

  @Test
  void existsReturnsFalseForNeverCreatedKey() {
    assertThat(journal.find(journal.journalKey("never-" + System.nanoTime()))).isEmpty();
  }

  @Test
  void existsReturnsTrueAfterAppend() {
    String key = journal.journalKey("exists-" + System.nanoTime());
    journal.append(
        JournalRef.untold(key), "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    assertThat(journal.find(key)).isPresent();
  }

  @Test
  void appendReturnsSequenceId() {
    String key = journal.journalKey("append-test-" + System.nanoTime());
    String id =
        journal.append(
            JournalRef.untold(key), "hello".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    assertThat(id).matches("\\d+");
  }

  @Test
  void appendReturnsMonotonicallyIncreasingIds() {
    String key = journal.journalKey("mono-" + System.nanoTime());
    String id1 =
        journal.append(
            JournalRef.untold(key), "first".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    String id2 =
        journal.append(
            JournalRef.untold(key), "second".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    assertThat(Long.parseLong(id2)).isGreaterThan(Long.parseLong(id1));
  }

  @Test
  void readAfterReturnsEntriesInOrder() {
    String key = journal.journalKey("read-after-" + System.nanoTime());
    String id1 =
        journal.append(
            JournalRef.untold(key),
            "payload1".getBytes(StandardCharsets.UTF_8),
            Duration.ofHours(1));
    String id2 =
        journal.append(
            JournalRef.untold(key),
            "payload2".getBytes(StandardCharsets.UTF_8),
            Duration.ofHours(1));
    String id3 =
        journal.append(
            JournalRef.untold(key),
            "payload3".getBytes(StandardCharsets.UTF_8),
            Duration.ofHours(1));

    List<RawJournalEntry> entries = journal.readAfter(JournalRef.untold(key), id1);

    assertThat(entries).hasSize(2);
    assertThat(entries.get(0).id()).isEqualTo(id2);
    assertThat(new String(entries.get(0).data(), StandardCharsets.UTF_8)).isEqualTo("payload2");
    assertThat(entries.get(1).id()).isEqualTo(id3);
    assertThat(new String(entries.get(1).data(), StandardCharsets.UTF_8)).isEqualTo("payload3");
  }

  @Test
  void readAfterReturnsEmptyForUnknownKey() {
    String key = journal.journalKey("nonexistent-" + System.nanoTime());
    List<RawJournalEntry> entries = journal.readAfter(JournalRef.untold(key), "0");
    assertThat(entries).isEmpty();
  }

  @Test
  void readLastReturnsLastNInChronologicalOrder() {
    String key = journal.journalKey("read-last-" + System.nanoTime());
    journal.append(
        JournalRef.untold(key), "first".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.append(
        JournalRef.untold(key), "second".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.append(
        JournalRef.untold(key), "third".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.append(
        JournalRef.untold(key), "fourth".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    List<RawJournalEntry> entries = journal.readLast(JournalRef.untold(key), 2);

    assertThat(entries).hasSize(2);
    assertThat(new String(entries.get(0).data(), StandardCharsets.UTF_8)).isEqualTo("third");
    assertThat(new String(entries.get(1).data(), StandardCharsets.UTF_8)).isEqualTo("fourth");
  }

  @Test
  void readLastReturnsEmptyForUnknownKey() {
    String key = journal.journalKey("nonexistent-" + System.nanoTime());
    List<RawJournalEntry> entries = journal.readLast(JournalRef.untold(key), 5);
    assertThat(entries).isEmpty();
  }

  @Test
  void readLastReturnsAllWhenCountExceedsSize() {
    String key = journal.journalKey("small-" + System.nanoTime());
    journal.append(
        JournalRef.untold(key), "one".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.append(
        JournalRef.untold(key), "two".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    List<RawJournalEntry> entries = journal.readLast(JournalRef.untold(key), 100);

    assertThat(entries).hasSize(2);
    assertThat(new String(entries.get(0).data(), StandardCharsets.UTF_8)).isEqualTo("one");
    assertThat(new String(entries.get(1).data(), StandardCharsets.UTF_8)).isEqualTo("two");
  }

  @Test
  void deleteDestroysRingbuffer() {
    String key = journal.journalKey("delete-" + System.nanoTime());
    journal.append(
        JournalRef.untold(key), "hello".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.append(
        JournalRef.untold(key), "world".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    journal.delete(JournalRef.untold(key));

    List<RawJournalEntry> entries = journal.readLast(JournalRef.untold(key), 100);
    assertThat(entries).isEmpty();
  }

  @Test
  void deleteDoesNotAffectOtherJournals() {
    String key1 = journal.journalKey("a-" + System.nanoTime());
    String key2 = journal.journalKey("b-" + System.nanoTime());
    journal.append(
        JournalRef.untold(key1), "a-event".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.append(
        JournalRef.untold(key2), "b-event".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    journal.delete(JournalRef.untold(key1));

    assertThat(journal.readLast(JournalRef.untold(key1), 100)).isEmpty();
    assertThat(journal.readLast(JournalRef.untold(key2), 100)).hasSize(1);
  }

  @Test
  void timestampIsPreserved() {
    String key = journal.journalKey("time-" + System.nanoTime());
    journal.append(
        JournalRef.untold(key), "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    List<RawJournalEntry> entries = journal.readLast(JournalRef.untold(key), 1);
    assertThat(entries).hasSize(1);
    assertThat(entries.getFirst().timestamp()).isNotNull();
  }

  @Test
  void isCompleteReturnsFalseForNonCompletedJournal() {
    String key = journal.journalKey("incomplete-" + System.nanoTime());
    journal.append(
        JournalRef.untold(key), "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));

    assertThat(journal.isComplete(JournalRef.untold(key))).isFalse();
  }

  @Test
  void isCompleteReturnsTrueAfterComplete() {
    String key = journal.journalKey("is-complete-" + System.nanoTime());
    journal.append(
        JournalRef.untold(key), "data".getBytes(StandardCharsets.UTF_8), Duration.ofHours(1));
    journal.complete(JournalRef.untold(key), Duration.ofHours(1));

    assertThat(journal.isComplete(JournalRef.untold(key))).isTrue();
  }

  @Test
  void journalKeyUsesConfiguredPrefix() {
    assertThat(journal.journalKey("my-stream")).isEqualTo("substrate:journal:my-stream");
  }

  @Test
  void readLastReturnsMoreEntriesThanOneRingbufferReadAllows() {
    String key = journal.journalKey("large-" + System.nanoTime());
    List<String> ids = appendMany(key, 2500);

    assertThat(journal.readLast(JournalRef.untold(key), Integer.MAX_VALUE))
        .extracting(RawJournalEntry::id)
        .containsExactlyElementsOf(ids);
  }

  @Test
  void readAfterStillReadsWhenTheBatchSizeIsLargerThanOneRingbufferReadAllows() {
    journal = new HazelcastJournalSpi(hazelcast, objectMapper, "substrate:journal:", 5000);
    String key = journal.journalKey("large-batch-" + System.nanoTime());
    List<String> ids = appendMany(key, 1500);

    assertThat(journal.readAfter(JournalRef.untold(key), ids.getFirst()))
        .extracting(RawJournalEntry::id)
        .containsExactlyElementsOf(ids.subList(1, ids.size()));
  }

  private List<String> appendMany(String key, int count) {
    List<String> ids = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      ids.add(journal.append(JournalRef.untold(key), new byte[] {1}, Duration.ofHours(1)));
    }
    return ids;
  }

  @Test
  void a_subscriber_far_behind_gets_every_entry_of_a_completed_journal() {
    HazelcastJournalSpi inBatches =
        new HazelcastJournalSpi(hazelcast, objectMapper, "substrate:journal:", 100);
    String key = inBatches.journalKey("far-behind-" + System.nanoTime());
    JournalContext context =
        new JournalContext(
            inBatches,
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
