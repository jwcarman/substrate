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

  @BeforeEach
  void setUp() {
    client = RedisTestContainer.client();
    journal = new RedisJournalSpi(client.connect().sync(), "substrate:journal:", 100_000);
  }

  @AfterEach
  void tearDown() {
    if (client != null) {
      client.shutdown();
    }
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
        new DefaultJournal<>(context, journal.create(key, Duration.ofHours(1)), UTF_8_STRINGS);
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
      JournalRef ref = journal.create(key, Duration.ofHours(1));
      for (int i = 0; i < 100; i++) {
        journal.append(ref, new byte[] {(byte) i}, Duration.ofHours(1));
      }
      List<String> ids = journal.readLast(ref, 100).stream().map(RawJournalEntry::id).toList();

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
