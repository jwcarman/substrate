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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.hazelcast.core.HazelcastInstance;
import com.hazelcast.map.IMap;
import com.hazelcast.ringbuffer.ReadResultSet;
import com.hazelcast.ringbuffer.Ringbuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.ObjectMapper;

@ExtendWith(MockitoExtension.class)
class HazelcastJournalSpiTest {

  @Mock private HazelcastInstance hazelcastInstance;
  @Mock private Ringbuffer<String> ringbuffer;
  @Mock private IMap<String, Boolean> completedMap;

  private final ObjectMapper objectMapper = new ObjectMapper();
  private HazelcastJournalSpi journal;

  @BeforeEach
  void setUp() {
    journal = new HazelcastJournalSpi(hazelcastInstance, objectMapper, "substrate:journal:", 100);
  }

  @Test
  void appendAddsToRingbufferAndReturnsSequenceId() {
    when(hazelcastInstance.<String>getRingbuffer("test-key")).thenReturn(ringbuffer);
    when(ringbuffer.add(anyString())).thenReturn(42L);

    String id =
        journal.append(
            JournalRef.untold("test-key"),
            "hello".getBytes(StandardCharsets.UTF_8),
            Duration.ofHours(1));

    assertThat(id).isEqualTo("42");
    verify(ringbuffer).add(anyString());
  }

  @Test
  void completeStoresMarkerInMap() {
    when(hazelcastInstance.<String, Boolean>getMap("substrate-journal-completed"))
        .thenReturn(completedMap);

    journal.complete(JournalRef.untold("test-key"), Duration.ofHours(1));

    verify(completedMap)
        .put(
            "test-key",
            Boolean.TRUE,
            Duration.ofHours(1).toMillis(),
            java.util.concurrent.TimeUnit.MILLISECONDS);
  }

  @Test
  void deleteDestroysRingbufferAndRemovesCompletionMarker() {
    when(hazelcastInstance.<String>getRingbuffer("test-key")).thenReturn(ringbuffer);
    when(hazelcastInstance.<String, Boolean>getMap("substrate-journal-completed"))
        .thenReturn(completedMap);

    journal.delete(JournalRef.untold("test-key"));

    verify(ringbuffer).destroy();
    verify(completedMap).remove("test-key");
  }

  @Test
  void isCompleteReturnsFalseWhenMapReturnsFalse() {
    when(hazelcastInstance.<String, Boolean>getMap("substrate-journal-completed"))
        .thenReturn(completedMap);
    when(completedMap.get("test-key")).thenReturn(null);

    assertThat(journal.isComplete(JournalRef.untold("test-key"))).isFalse();
  }

  @Test
  void isCompleteReturnsTrueWhenMapReturnsTrue() {
    when(hazelcastInstance.<String, Boolean>getMap("substrate-journal-completed"))
        .thenReturn(completedMap);
    when(completedMap.get("test-key")).thenReturn(Boolean.TRUE);

    assertThat(journal.isComplete(JournalRef.untold("test-key"))).isTrue();
  }

  @Test
  void journalKeyUsesConfiguredPrefix() {
    assertThat(journal.journalKey("my-stream")).isEqualTo("substrate:journal:my-stream");
  }

  @Test
  void readAfterThrowsWhenTheReadFails() {
    when(hazelcastInstance.<String>getRingbuffer("test-key")).thenReturn(ringbuffer);
    when(ringbuffer.tailSequence()).thenReturn(10L);
    when(ringbuffer.headSequence()).thenReturn(0L);
    CompletableFuture<ReadResultSet<String>> failedFuture = new CompletableFuture<>();
    failedFuture.completeExceptionally(new RuntimeException("read failed"));
    when(ringbuffer.readManyAsync(anyLong(), anyInt(), anyInt(), any())).thenReturn(failedFuture);

    assertThatThrownBy(() -> journal.readAfter(JournalRef.untold("test-key"), "0"))
        .hasRootCauseMessage("read failed");
  }

  @Test
  void readAfterReturnsWhatItReadBeforeAFailure() {
    var twoBatches =
        new HazelcastJournalSpi(hazelcastInstance, objectMapper, "substrate:journal:", 1500);
    when(hazelcastInstance.<String>getRingbuffer("test-key")).thenReturn(ringbuffer);
    when(ringbuffer.tailSequence()).thenReturn(1500L);
    when(ringbuffer.headSequence()).thenReturn(0L);
    ReadResultSet<String> firstBatch = mock();
    when(firstBatch.readCount()).thenReturn(1000);
    when(firstBatch.get(anyInt()))
        .thenReturn("{\"data\":\"\",\"timestamp\":\"2026-12-31T00:00:00Z\"}");
    when(ringbuffer.readManyAsync(anyLong(), anyInt(), anyInt(), any()))
        .thenReturn(CompletableFuture.completedFuture(firstBatch))
        .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("read failed")));

    assertThat(twoBatches.readAfter(JournalRef.untold("test-key"), "0")).hasSize(1000);
  }

  @Test
  void readLastThrowsWhenTheReadFails() {
    when(hazelcastInstance.<String>getRingbuffer("test-key")).thenReturn(ringbuffer);
    when(ringbuffer.tailSequence()).thenReturn(5L);
    when(ringbuffer.headSequence()).thenReturn(0L);
    CompletableFuture<ReadResultSet<String>> failedFuture = new CompletableFuture<>();
    failedFuture.completeExceptionally(new RuntimeException("read failed"));
    when(ringbuffer.readManyAsync(anyLong(), anyInt(), anyInt(), any())).thenReturn(failedFuture);

    assertThatThrownBy(() -> journal.readLast(JournalRef.untold("test-key"), 5))
        .hasRootCauseMessage("read failed");
  }

  @Test
  void readAfterThrowsWhenTheFirstEntryIsCorrupt() {
    when(hazelcastInstance.<String>getRingbuffer("test-key")).thenReturn(ringbuffer);
    when(ringbuffer.tailSequence()).thenReturn(0L);
    when(ringbuffer.headSequence()).thenReturn(0L);

    var resultSet =
        new ReadResultSet<String>() {
          @Override
          public int readCount() {
            return 1;
          }

          @Override
          public String get(int index) {
            return "not valid json at all";
          }

          @Override
          public long getSequence(int index) {
            return 0;
          }

          @Override
          public long getNextSequenceToReadFrom() {
            return 1;
          }

          @Override
          public int size() {
            return 1;
          }

          @Override
          public java.util.Iterator<String> iterator() {
            return List.of("not valid json at all").iterator();
          }
        };

    CompletableFuture<ReadResultSet<String>> future = CompletableFuture.completedFuture(resultSet);
    when(ringbuffer.readManyAsync(anyLong(), anyInt(), anyInt(), any())).thenReturn(future);

    assertThatThrownBy(() -> journal.readAfter(JournalRef.untold("test-key"), "-1"))
        .hasMessageContaining("Failed to deserialize journal entry");
  }

  @Test
  void completeWithNullRetentionTtlStoresMarkerWithoutTtl() {
    when(hazelcastInstance.<String, Boolean>getMap("substrate-journal-completed"))
        .thenReturn(completedMap);

    journal.complete(JournalRef.untold("test-key"), null);

    verify(completedMap).put("test-key", Boolean.TRUE);
  }

  @Test
  void completeWithZeroRetentionTtlStoresMarkerWithoutTtl() {
    when(hazelcastInstance.<String, Boolean>getMap("substrate-journal-completed"))
        .thenReturn(completedMap);

    journal.complete(JournalRef.untold("test-key"), Duration.ZERO);

    verify(completedMap).put("test-key", Boolean.TRUE);
  }

  @Test
  void readAfterReturnsEmptyWhenTailSequenceIsNegativeOne() {
    when(hazelcastInstance.<String>getRingbuffer("test-key")).thenReturn(ringbuffer);
    when(ringbuffer.tailSequence()).thenReturn(-1L);

    List<RawJournalEntry> entries = journal.readAfter(JournalRef.untold("test-key"), "0");

    assertThat(entries).isEmpty();
  }

  @Test
  void readAfterReturnsEmptyWhenStartSequenceExceedsTailSequence() {
    when(hazelcastInstance.<String>getRingbuffer("test-key")).thenReturn(ringbuffer);
    when(ringbuffer.tailSequence()).thenReturn(5L);

    List<RawJournalEntry> entries = journal.readAfter(JournalRef.untold("test-key"), "10");

    assertThat(entries).isEmpty();
  }

  @Test
  void readLastReturnsEmptyWhenTailSequenceIsNegativeOne() {
    when(hazelcastInstance.<String>getRingbuffer("test-key")).thenReturn(ringbuffer);
    when(ringbuffer.tailSequence()).thenReturn(-1L);

    List<RawJournalEntry> entries = journal.readLast(JournalRef.untold("test-key"), 5);

    assertThat(entries).isEmpty();
  }

  @Test
  void readLastReturnsEmptyWhenReadCountIsZero() {
    when(hazelcastInstance.<String>getRingbuffer("test-key")).thenReturn(ringbuffer);
    when(ringbuffer.tailSequence()).thenReturn(5L);
    when(ringbuffer.headSequence()).thenReturn(0L);

    // count=0 -> startSequence = max(0, 5-0+1) = 6 -> readCount = 5-6+1 = 0
    List<RawJournalEntry> entries = journal.readLast(JournalRef.untold("test-key"), 0);

    assertThat(entries).isEmpty();
  }
}
