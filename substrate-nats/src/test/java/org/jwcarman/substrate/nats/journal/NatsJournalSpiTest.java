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
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.nats.client.Connection;
import io.nats.client.JetStream;
import io.nats.client.JetStreamApiException;
import io.nats.client.JetStreamManagement;
import io.nats.client.JetStreamSubscription;
import io.nats.client.KeyValueManagement;
import io.nats.client.Message;
import io.nats.client.PullSubscribeOptions;
import io.nats.client.PurgeOptions;
import io.nats.client.api.Error;
import io.nats.client.api.KeyValueStatus;
import io.nats.client.api.MessageInfo;
import io.nats.client.api.PublishAck;
import io.nats.client.api.StreamConfiguration;
import io.nats.client.impl.NatsJetStreamMetaData;
import io.nats.client.impl.NatsMessage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class NatsJournalSpiTest {

  @Mock private Connection connection;
  @Mock private JetStream jetStream;
  @Mock private JetStreamManagement jsm;
  @Mock private PublishAck publishAck;

  @Test
  void appendReturnsSequenceNumber() throws Exception {
    wireConnectionForConstruction();
    when(jetStream.publish(any(NatsMessage.class))).thenReturn(publishAck);
    when(publishAck.getSeqno()).thenReturn(42L);

    NatsJournalSpi journal = createJournal();
    String id =
        journal.append(
            JournalRef.untold("substrate:journal:test"),
            "hello".getBytes(StandardCharsets.UTF_8),
            Duration.ofHours(1));

    assertThat(id).isEqualTo("42");
  }

  @Test
  void appendThrowsUncheckedIOExceptionOnIOError() throws Exception {
    wireConnectionForConstruction();
    when(jetStream.publish(any(NatsMessage.class))).thenThrow(new IOException("write failed"));

    NatsJournalSpi journal = createJournal();
    byte[] data = "data".getBytes(StandardCharsets.UTF_8);
    Duration ttl = Duration.ofHours(1);
    assertThatThrownBy(() -> journal.append(JournalRef.untold("substrate:journal:test"), data, ttl))
        .isInstanceOf(UncheckedIOException.class);
  }

  @Test
  void journalKeyUsesConfiguredPrefix() throws Exception {
    wireConnectionForConstruction();

    NatsJournalSpi journal = createJournal();
    assertThat(journal.journalKey("my-stream")).isEqualTo("substrate:journal:my-stream");
  }

  @Test
  void constructorHandlesExistingStream() throws Exception {
    when(connection.jetStream()).thenReturn(jetStream);
    when(connection.jetStreamManagement()).thenReturn(jsm);
    JetStreamApiException existsException = mockApiException(10058);
    when(jsm.addStream(any(StreamConfiguration.class))).thenThrow(existsException);
    when(jsm.updateStream(any(StreamConfiguration.class))).thenReturn(null);

    NatsJournalSpi journal = createJournal();
    assertThat(journal).isNotNull();
    verify(jsm).updateStream(any(StreamConfiguration.class));
  }

  @Test
  void constructorThrowsOnIOException() throws Exception {
    when(connection.jetStream()).thenThrow(new IOException("connection failed"));

    assertThatThrownBy(this::createJournal).isInstanceOf(UncheckedIOException.class);
  }

  @Test
  void appendThrowsIllegalStateExceptionOnJetStreamApiError() throws Exception {
    wireConnectionForConstruction();
    JetStreamApiException apiException = mockApiException(500);
    when(jetStream.publish(any(NatsMessage.class))).thenThrow(apiException);

    NatsJournalSpi journal = createJournal();
    byte[] data = "data".getBytes(StandardCharsets.UTF_8);
    Duration ttl = Duration.ofHours(1);
    assertThatThrownBy(() -> journal.append(JournalRef.untold("substrate:journal:test"), data, ttl))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Failed to publish to NATS JetStream");
  }

  @Test
  void completeThrowsUncheckedIOExceptionOnIOError() throws Exception {
    wireConnectionForConstruction();
    when(connection.keyValueManagement()).thenThrow(new IOException("kv failed"));

    NatsJournalSpi journal = createJournal();
    Duration ttl = Duration.ofHours(1);
    assertThatThrownBy(() -> journal.complete(JournalRef.untold("substrate:journal:test"), ttl))
        .isInstanceOf(UncheckedIOException.class)
        .hasMessageContaining("Failed to mark journal as complete");
  }

  @Test
  void completeThrowsIllegalStateExceptionOnJetStreamApiError() throws Exception {
    wireConnectionForConstruction();
    var kvm = mock(KeyValueManagement.class);
    when(connection.keyValueManagement()).thenReturn(kvm);
    KeyValueStatus status = mock(KeyValueStatus.class);
    when(kvm.getStatus(anyString())).thenReturn(status);
    var kv = mock(io.nats.client.KeyValue.class);
    when(connection.keyValue(anyString())).thenReturn(kv);
    JetStreamApiException apiException = mockApiException(500);
    when(kv.put(anyString(), any(byte[].class))).thenThrow(apiException);

    NatsJournalSpi journal = createJournal();
    Duration ttl = Duration.ofHours(1);
    assertThatThrownBy(() -> journal.complete(JournalRef.untold("substrate:journal:test"), ttl))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Failed to mark journal as complete");
  }

  @Test
  void isCompleteThrowsOnIOException() throws Exception {
    wireConnectionForConstruction();
    when(connection.keyValueManagement()).thenThrow(new IOException("kv failed"));

    NatsJournalSpi journal = createJournal();
    assertThatThrownBy(() -> journal.isComplete(JournalRef.untold("substrate:journal:test")))
        .isInstanceOf(UncheckedIOException.class);
  }

  @Test
  void isCompleteThrowsOnJetStreamApiException() throws Exception {
    wireConnectionForConstruction();
    JetStreamApiException apiException = mockApiException(500);
    var kvm = mock(KeyValueManagement.class);
    when(connection.keyValueManagement()).thenReturn(kvm);
    when(kvm.getStatus(anyString())).thenThrow(apiException);
    JetStreamApiException createException = mockApiException(500);
    when(kvm.create(any())).thenThrow(createException);

    NatsJournalSpi journal = createJournal();
    assertThatThrownBy(() -> journal.isComplete(JournalRef.untold("substrate:journal:test")))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void deleteIgnoresIOException() throws Exception {
    wireConnectionForConstruction();
    when(jsm.purgeStream(anyString(), any(PurgeOptions.class)))
        .thenThrow(new IOException("purge failed"));

    NatsJournalSpi journal = createJournal();
    assertThatNoException()
        .isThrownBy(() -> journal.delete(JournalRef.untold("substrate:journal:test")));
  }

  @Test
  void deleteIgnoresJetStreamApiException() throws Exception {
    wireConnectionForConstruction();
    JetStreamApiException apiException = mockApiException(500);
    when(jsm.purgeStream(anyString(), any(PurgeOptions.class))).thenThrow(apiException);

    NatsJournalSpi journal = createJournal();
    assertThatNoException()
        .isThrownBy(() -> journal.delete(JournalRef.untold("substrate:journal:test")));
    // No exception thrown — JetStreamApiException is silently ignored
  }

  @Test
  void readAfterThrowsOnIOException() throws Exception {
    wireConnectionForConstruction();
    when(jsm.getLastMessage(anyString(), anyString()))
        .thenThrow(new IOException("stream info failed"));

    NatsJournalSpi journal = createJournal();
    assertThatThrownBy(() -> journal.readAfter(JournalRef.untold("substrate:journal:test"), "1"))
        .isInstanceOf(UncheckedIOException.class);
  }

  @Test
  void readAfterThrowsOnJetStreamApiException() throws Exception {
    wireConnectionForConstruction();
    JetStreamApiException apiException = mockApiException(500);
    when(jsm.getLastMessage(anyString(), anyString())).thenThrow(apiException);

    NatsJournalSpi journal = createJournal();
    assertThatThrownBy(() -> journal.readAfter(JournalRef.untold("substrate:journal:test"), "1"))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void readLastThrowsOnIOException() throws Exception {
    wireConnectionForConstruction();
    when(jsm.getLastMessage(anyString(), anyString()))
        .thenThrow(new IOException("stream info failed"));

    NatsJournalSpi journal = createJournal();
    assertThatThrownBy(() -> journal.readLast(JournalRef.untold("substrate:journal:test"), 10))
        .isInstanceOf(UncheckedIOException.class);
  }

  @Test
  void readLastThrowsOnJetStreamApiException() throws Exception {
    wireConnectionForConstruction();
    JetStreamApiException apiException = mockApiException(500);
    when(jsm.getLastMessage(anyString(), anyString())).thenThrow(apiException);

    NatsJournalSpi journal = createJournal();
    assertThatThrownBy(() -> journal.readLast(JournalRef.untold("substrate:journal:test"), 10))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void existsThrowsOnIOException() throws Exception {
    wireConnectionForConstruction();
    when(jsm.getStreamInfo(anyString(), any())).thenThrow(new IOException("stream info failed"));

    NatsJournalSpi journal = createJournal();
    assertThatThrownBy(() -> journal.find("substrate:journal:test"))
        .isInstanceOf(UncheckedIOException.class);
  }

  @Test
  void aJournalWithoutMessagesIsEmpty() throws Exception {
    wireConnectionForConstruction();
    JetStreamApiException noMessage = mockApiException(10037);
    when(jsm.getLastMessage(anyString(), anyString())).thenThrow(noMessage);

    NatsJournalSpi journal = createJournal();
    assertThat(journal.readAfter(JournalRef.untold("substrate:journal:test"), "1")).isEmpty();
    assertThat(journal.readLast(JournalRef.untold("substrate:journal:test"), 10)).isEmpty();
  }

  @Test
  void aCaughtUpReadCreatesNoConsumer() throws Exception {
    wireConnectionForConstruction();
    lastMessageIs(7);

    NatsJournalSpi journal = createJournal();
    assertThat(journal.readAfter(JournalRef.untold("substrate:journal:test"), "7")).isEmpty();
    verify(jetStream, never()).subscribe(anyString(), any(PullSubscribeOptions.class));
  }

  @Test
  void aReadThatGetsOnlyPartInTimeThrows() throws Exception {
    wireConnectionForConstruction();
    lastMessageIs(9);
    JetStreamSubscription consumer = mock(JetStreamSubscription.class);
    when(jetStream.subscribe(anyString(), any(PullSubscribeOptions.class))).thenReturn(consumer);
    Message eighth = messageWithSequence(8);
    when(consumer.nextMessage(any(Duration.class))).thenReturn(eighth).thenReturn(null);

    NatsJournalSpi journal = createJournal();
    assertThatThrownBy(() -> journal.readAfter(JournalRef.untold("substrate:journal:test"), "7"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("8 of 9");
    verify(consumer).unsubscribe();
  }

  private void lastMessageIs(long sequence) throws Exception {
    MessageInfo last = mock(MessageInfo.class);
    when(last.getSeq()).thenReturn(sequence);
    when(jsm.getLastMessage(anyString(), anyString())).thenReturn(last);
  }

  private static Message messageWithSequence(long sequence) {
    Message message = mock(Message.class);
    NatsJetStreamMetaData metaData = mock(NatsJetStreamMetaData.class);
    when(metaData.streamSequence()).thenReturn(sequence);
    when(message.metaData()).thenReturn(metaData);
    return message;
  }

  @Test
  void constructorThrowsIllegalStateOnNon10058ApiError() throws Exception {
    when(connection.jetStream()).thenReturn(jetStream);
    when(connection.jetStreamManagement()).thenReturn(jsm);
    JetStreamApiException apiException = mockApiException(500);
    when(jsm.addStream(any(StreamConfiguration.class))).thenThrow(apiException);

    assertThatThrownBy(this::createJournal)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Failed to create NATS JetStream stream");
  }

  @Test
  void constructorThrowsUncheckedIOExceptionWhenUpdateStreamFailsWithIOException()
      throws Exception {
    when(connection.jetStream()).thenReturn(jetStream);
    when(connection.jetStreamManagement()).thenReturn(jsm);
    JetStreamApiException existsException = mockApiException(10058);
    when(jsm.addStream(any(StreamConfiguration.class))).thenThrow(existsException);
    when(jsm.updateStream(any(StreamConfiguration.class)))
        .thenThrow(new IOException("update failed"));

    assertThatThrownBy(this::createJournal)
        .isInstanceOf(UncheckedIOException.class)
        .hasMessageContaining("Failed to update NATS JetStream stream");
  }

  @Test
  void constructorThrowsIllegalStateWhenUpdateStreamFailsWithApiException() throws Exception {
    when(connection.jetStream()).thenReturn(jetStream);
    when(connection.jetStreamManagement()).thenReturn(jsm);
    JetStreamApiException existsException = mockApiException(10058);
    when(jsm.addStream(any(StreamConfiguration.class))).thenThrow(existsException);
    JetStreamApiException updateException = mockApiException(999);
    when(jsm.updateStream(any(StreamConfiguration.class))).thenThrow(updateException);

    assertThatThrownBy(this::createJournal)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Failed to update NATS JetStream stream");
  }

  @Test
  void isCompleteReturnsTrueWhenEntryExists() throws Exception {
    wireConnectionForConstruction();
    var kvm = mock(KeyValueManagement.class);
    when(connection.keyValueManagement()).thenReturn(kvm);
    KeyValueStatus status = mock(KeyValueStatus.class);
    when(kvm.getStatus(anyString())).thenReturn(status);
    var kv = mock(io.nats.client.KeyValue.class);
    when(connection.keyValue(anyString())).thenReturn(kv);
    var entry = mock(io.nats.client.api.KeyValueEntry.class);
    when(kv.get(anyString())).thenReturn(entry);

    NatsJournalSpi journal = createJournal();
    assertThat(journal.isComplete(JournalRef.untold("substrate:journal:test"))).isTrue();
  }

  @Test
  void completeSucceedsOnHappyPath() throws Exception {
    wireConnectionForConstruction();
    var kvm = mock(KeyValueManagement.class);
    when(connection.keyValueManagement()).thenReturn(kvm);
    KeyValueStatus status = mock(KeyValueStatus.class);
    when(kvm.getStatus(anyString())).thenReturn(status);
    var kv = mock(io.nats.client.KeyValue.class);
    when(connection.keyValue(anyString())).thenReturn(kv);

    NatsJournalSpi journal = createJournal();
    assertThatNoException()
        .isThrownBy(() ->
            journal.complete(JournalRef.untold("substrate:journal:test"), Duration.ofHours(1)));
    verify(kv).put(anyString(), any(byte[].class));
  }

  @Test
  void ensureCompletedBucketCreatesWhenNotFound() throws Exception {
    wireConnectionForConstruction();
    var kvm = mock(KeyValueManagement.class);
    when(connection.keyValueManagement()).thenReturn(kvm);
    JetStreamApiException notFound = mockApiException(404);
    when(kvm.getStatus(anyString())).thenThrow(notFound);
    KeyValueStatus status = mock(KeyValueStatus.class);
    when(kvm.create(any())).thenReturn(status);
    var kv = mock(io.nats.client.KeyValue.class);
    when(connection.keyValue(anyString())).thenReturn(kv);
    var entry = mock(io.nats.client.api.KeyValueEntry.class);
    when(kv.get(anyString())).thenReturn(entry);

    NatsJournalSpi journal = createJournal();
    assertThat(journal.isComplete(JournalRef.untold("substrate:journal:test"))).isTrue();
    verify(kvm).create(any());
  }

  private void wireConnectionForConstruction() throws Exception {
    when(connection.jetStream()).thenReturn(jetStream);
    when(connection.jetStreamManagement()).thenReturn(jsm);
    lenient().when(jsm.addStream(any(StreamConfiguration.class))).thenReturn(null);
  }

  private NatsJournalSpi createJournal() {
    return new NatsJournalSpi(
        connection,
        "substrate:journal:",
        "substrate-journal",
        Duration.ofHours(24),
        100000,
        Duration.ofMillis(50),
        10);
  }

  private JetStreamApiException mockApiException(int apiErrorCode) {
    Error error = mock(Error.class);
    lenient().when(error.getCode()).thenReturn(apiErrorCode);
    lenient().when(error.getApiErrorCode()).thenReturn(apiErrorCode);
    lenient().when(error.getDescription()).thenReturn("stream already exists");
    return new JetStreamApiException(error);
  }
}
