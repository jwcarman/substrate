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
package org.jwcarman.substrate.core.journal;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class AbstractJournalSpiTest {

  @Test
  void journalKeyPrependsPrefix() {
    StubJournalSpi spi = new StubJournalSpi("myprefix:");
    assertThat(spi.journalKey("myjournal")).isEqualTo("myprefix:myjournal");
  }

  @Test
  void journalKeyWithEmptyPrefix() {
    StubJournalSpi spi = new StubJournalSpi("");
    assertThat(spi.journalKey("myjournal")).isEqualTo("myjournal");
  }

  @Test
  void prefixReturnsConstructorValue() {
    StubJournalSpi spi = new StubJournalSpi("test:");
    assertThat(spi.exposedPrefix()).isEqualTo("test:");
  }

  @Test
  void generateEntryIdReturnsNonNullUuid() {
    StubJournalSpi spi = new StubJournalSpi("prefix:");
    String id = spi.exposedGenerateEntryId();
    assertThat(id).isNotNull().isNotEmpty();
  }

  @Test
  void sweepReturnsZero() {
    StubJournalSpi spi = new StubJournalSpi("prefix:");
    assertThat(spi.sweep(100)).isZero();
  }

  @Test
  void generateEntryIdReturnsUniqueValues() {
    StubJournalSpi spi = new StubJournalSpi("prefix:");
    String id1 = spi.exposedGenerateEntryId();
    String id2 = spi.exposedGenerateEntryId();
    assertThat(id1).isNotEqualTo(id2);
  }

  /** Minimal concrete subclass that exposes protected methods for testing. */
  private static class StubJournalSpi extends AbstractJournalSpi {

    StubJournalSpi(String prefix) {
      super(prefix);
    }

    String exposedPrefix() {
      return prefix();
    }

    String exposedGenerateEntryId() {
      return generateEntryId();
    }

    @Override
    public JournalRef create(String key, Duration inactivityTtl) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Comparator<String> idOrder() {
      throw new UnsupportedOperationException();
    }

    @Override
    public String append(JournalRef journal, byte[] data, Duration ttl) {
      throw new UnsupportedOperationException();
    }

    @Override
    public List<RawJournalEntry> readAfter(JournalRef journal, String afterId) {
      throw new UnsupportedOperationException();
    }

    @Override
    public List<RawJournalEntry> readLast(JournalRef journal, int count) {
      throw new UnsupportedOperationException();
    }

    @Override
    public void complete(JournalRef journal, Duration retentionTtl) {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean delete(JournalRef journal) {
      throw new UnsupportedOperationException();
    }

    @Override
    public boolean isComplete(JournalRef journal) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Optional<JournalRef> find(String key) {
      throw new UnsupportedOperationException();
    }
  }
}
