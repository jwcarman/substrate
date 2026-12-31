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
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.nats.client.Connection;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.nats.AbstractNatsIT;
import org.jwcarman.substrate.nats.NatsTestContainer;

class NatsJournalSpiIT extends AbstractNatsIT {

  private NatsJournalSpi journal;

  @BeforeEach
  void setUp() {
    journal =
        new NatsJournalSpi(
            connection, "substrate:journal:", "spi", 100_000, Duration.ofSeconds(2), 10);
  }

  @Test
  void journalKeyUsesConfiguredPrefix() {
    assertThat(journal.journalKey("my-stream")).isEqualTo("substrate:journal:my-stream");
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Once_the_connection_is_closed {

    private JournalRef ref;
    private String id;
    private NatsJournalSpi disconnected;

    @BeforeEach
    void close_the_connection() throws Exception {
      ref = journal.create("closed-" + System.nanoTime(), Duration.ofHours(1));
      id = journal.append(ref, new byte[] {1}, Duration.ofHours(1));
      Connection closing = NatsTestContainer.connect();
      disconnected =
          new NatsJournalSpi(
              closing, "substrate:journal:", "spi", 100_000, Duration.ofSeconds(2), 10);
      closing.close();
    }

    @Test
    void read_after_throws() {
      assertThatThrownBy(() -> disconnected.readAfter(ref, id))
          .isInstanceOf(RuntimeException.class);
    }

    @Test
    void read_last_throws() {
      assertThatThrownBy(() -> disconnected.readLast(ref, 1)).isInstanceOf(RuntimeException.class);
    }

    @Test
    void is_complete_throws() {
      assertThatThrownBy(() -> disconnected.isComplete(ref)).isInstanceOf(RuntimeException.class);
    }

    @Test
    void find_throws() {
      String key = ref.key();

      assertThatThrownBy(() -> disconnected.find(key)).isInstanceOf(RuntimeException.class);
    }
  }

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
