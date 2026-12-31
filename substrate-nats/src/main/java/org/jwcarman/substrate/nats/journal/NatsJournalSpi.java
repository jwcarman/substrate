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

import io.nats.client.Connection;
import io.nats.client.JetStream;
import io.nats.client.JetStreamApiException;
import io.nats.client.JetStreamManagement;
import io.nats.client.JetStreamSubscription;
import io.nats.client.Message;
import io.nats.client.PullSubscribeOptions;
import io.nats.client.PurgeOptions;
import io.nats.client.api.ConsumerConfiguration;
import io.nats.client.api.DeliverPolicy;
import io.nats.client.api.KeyValueConfiguration;
import io.nats.client.api.RetentionPolicy;
import io.nats.client.api.StorageType;
import io.nats.client.api.StreamConfiguration;
import io.nats.client.api.StreamInfo;
import io.nats.client.api.StreamInfoOptions;
import io.nats.client.api.Subject;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.jwcarman.substrate.core.journal.AbstractJournalSpi;
import org.jwcarman.substrate.core.journal.JournalIdOrder;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;

public class NatsJournalSpi extends AbstractJournalSpi {

  private static final String SUBJECT_PREFIX = "substrate.journal.";
  private static final String COMPLETED_BUCKET = "substrate-journal-completed";
  private static final String READ_FAILED = "Failed to read from NATS JetStream";

  /** What the server answers when a subject has no messages. */
  private static final int NO_MESSAGE_FOUND = 10037;

  private static final int MAX_BATCH_SIZE = 1000;

  private final JetStream jetStream;
  private final JetStreamManagement jsm;
  private final Connection connection;
  private final String streamName;
  private final Duration fetchTimeout;
  private final int tailBatchSize;

  public NatsJournalSpi(
      Connection connection,
      String prefix,
      String streamName,
      Duration maxAge,
      long maxMessages,
      Duration fetchTimeout,
      int tailBatchSize) {
    super(prefix);
    this.connection = connection;
    this.streamName = streamName;
    this.fetchTimeout = fetchTimeout;
    this.tailBatchSize = tailBatchSize;
    try {
      this.jetStream = connection.jetStream();
      this.jsm = connection.jetStreamManagement();
      ensureStreamExists(maxAge, maxMessages);
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to initialize NATS JetStream", e);
    }
  }

  /** Does nothing: a journal exists from its first entry. */
  @Override
  public JournalRef create(String key, Duration inactivityTtl) {
    return JournalRef.untold(key);
  }

  @Override
  public String append(JournalRef journal, byte[] data, Duration ttl) {
    String key = journal.key();
    try {
      String subject = toSubject(key);

      io.nats.client.impl.NatsMessage message =
          io.nats.client.impl.NatsMessage.builder()
              .subject(subject)
              .headers(
                  new io.nats.client.impl.Headers()
                      .add("timestamp", Instant.now().toString())
                      .add("journalKey", key))
              .data(data)
              .build();

      var ack = jetStream.publish(message);
      return String.valueOf(ack.getSeqno());
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to publish to NATS JetStream", e);
    } catch (JetStreamApiException e) {
      throw new IllegalStateException("Failed to publish to NATS JetStream", e);
    }
  }

  @Override
  public Comparator<String> idOrder() {
    return JournalIdOrder.byNumber();
  }

  @Override
  public List<RawJournalEntry> readAfter(JournalRef journal, String afterId) {
    String key = journal.key();
    long after = Long.parseLong(afterId);
    return read(
        key,
        after,
        ConsumerConfiguration.builder()
            .deliverPolicy(DeliverPolicy.ByStartSequence)
            .startSequence(after + 1),
        tailBatchSize);
  }

  @Override
  public List<RawJournalEntry> readLast(JournalRef journal, int count) {
    String key = journal.key();
    List<RawJournalEntry> all =
        read(
            key,
            0,
            ConsumerConfiguration.builder().deliverPolicy(DeliverPolicy.All),
            MAX_BATCH_SIZE);
    return List.copyOf(all.subList(Math.max(0, all.size() - count), all.size()));
  }

  @Override
  public void complete(JournalRef journal, Duration retentionTtl) {
    String key = journal.key();
    try {
      ensureCompletedBucketExists();
      var kv = connection.keyValue(COMPLETED_BUCKET);
      kv.put(key.replace(':', '.'), "true".getBytes(StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to mark journal as complete", e);
    } catch (JetStreamApiException e) {
      throw new IllegalStateException("Failed to mark journal as complete", e);
    }
  }

  private void ensureCompletedBucketExists() throws IOException, JetStreamApiException {
    var kvm = connection.keyValueManagement();
    try {
      kvm.getStatus(COMPLETED_BUCKET);
    } catch (JetStreamApiException _) {
      kvm.create(
          KeyValueConfiguration.builder().name(COMPLETED_BUCKET).maxHistoryPerKey(1).build());
    }
  }

  @Override
  public boolean isComplete(JournalRef journal) {
    String key = journal.key();
    try {
      ensureCompletedBucketExists();
      var kv = connection.keyValue(COMPLETED_BUCKET);
      var entry = kv.get(key.replace(':', '.'));
      return entry != null;
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to tell whether a journal is complete", e);
    } catch (JetStreamApiException e) {
      throw new IllegalStateException("Failed to tell whether a journal is complete", e);
    }
  }

  @Override
  public Optional<JournalRef> find(String key) {
    return exists(key) ? Optional.of(JournalRef.untold(key)) : Optional.empty();
  }

  private boolean exists(String key) {
    try {
      return getSubjectMessageCount(toSubject(key)) > 0;
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to tell whether a journal exists", e);
    } catch (JetStreamApiException e) {
      throw new IllegalStateException("Failed to tell whether a journal exists", e);
    }
  }

  @Override
  public boolean delete(JournalRef journal) {
    String key = journal.key();
    String subject = toSubject(key);
    try {
      jsm.purgeStream(streamName, PurgeOptions.subject(subject));
      ensureCompletedBucketExists();
      connection.keyValue(COMPLETED_BUCKET).purge(key.replace(':', '.'));
    } catch (IOException | JetStreamApiException _) {
      // Stream or subject doesn't exist — safe to ignore
    }
    return true;
  }

  private void ensureStreamExists(Duration maxAge, long maxMessages) {
    StreamConfiguration config =
        StreamConfiguration.builder()
            .name(streamName)
            .subjects(SUBJECT_PREFIX + ">")
            .retentionPolicy(RetentionPolicy.Limits)
            .storageType(StorageType.File)
            .maxAge(maxAge)
            .maxMessages(maxMessages)
            .build();
    try {
      jsm.addStream(config);
    } catch (JetStreamApiException e) {
      if (e.getApiErrorCode() == 10058) {
        try {
          jsm.updateStream(config);
        } catch (IOException ex) {
          throw new UncheckedIOException("Failed to update NATS JetStream stream", ex);
        } catch (JetStreamApiException ex) {
          throw new IllegalStateException("Failed to update NATS JetStream stream", ex);
        }
      } else {
        throw new IllegalStateException("Failed to create NATS JetStream stream", e);
      }
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to create NATS JetStream stream", e);
    }
  }

  private String toSubject(String key) {
    return SUBJECT_PREFIX + key.replace(':', '.');
  }

  /**
   * Reads everything after the given sequence, up to the journal's last message as of now.
   *
   * <p>The client answers a pull with {@code null} both when there are no more messages and when
   * they didn't come in time. So this asks for the last sequence first, and a read that doesn't get
   * that far has failed.
   */
  private List<RawJournalEntry> read(
      String key, long after, ConsumerConfiguration.Builder consumer, int batchSize) {
    String subject = toSubject(key);
    try {
      long last = lastSequence(subject);
      if (last <= after) {
        return List.of();
      }
      JetStreamSubscription subscription =
          jetStream.subscribe(
              subject,
              PullSubscribeOptions.builder().stream(streamName)
                  .configuration(consumer.filterSubject(subject).build())
                  .build());
      try {
        return readUpTo(last, subscription, key, Math.max(batchSize, 1));
      } finally {
        subscription.unsubscribe();
      }
    } catch (IOException e) {
      throw new UncheckedIOException(READ_FAILED, e);
    } catch (JetStreamApiException e) {
      throw new IllegalStateException(READ_FAILED, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(READ_FAILED, e);
    }
  }

  private List<RawJournalEntry> readUpTo(
      long last, JetStreamSubscription subscription, String key, int batchSize)
      throws InterruptedException {
    List<RawJournalEntry> entries = new ArrayList<>();
    long reached = 0;
    while (reached < last) {
      subscription.pullNoWait(batchSize);
      for (int i = 0; i < batchSize && reached < last; i++) {
        Message message = subscription.nextMessage(fetchTimeout);
        if (message == null) {
          throw new IllegalStateException(
              READ_FAILED + ": got to message " + reached + " of " + last + " in time");
        }
        entries.add(toJournalEntry(message, key));
        reached = message.metaData().streamSequence();
      }
    }
    return entries;
  }

  /** Returns the sequence of the subject's last message, or 0 if it has none. */
  private long lastSequence(String subject) throws IOException, JetStreamApiException {
    try {
      return jsm.getLastMessage(streamName, subject).getSeq();
    } catch (JetStreamApiException e) {
      if (e.getApiErrorCode() == NO_MESSAGE_FOUND) {
        return 0;
      }
      throw e;
    }
  }

  private long getSubjectMessageCount(String subject) throws IOException, JetStreamApiException {
    StreamInfo info = jsm.getStreamInfo(streamName, StreamInfoOptions.filterSubjects(subject));
    List<Subject> subjects = info.getStreamState().getSubjects();
    if (subjects.isEmpty()) {
      return 0;
    }
    return subjects.getFirst().getCount();
  }

  private RawJournalEntry toJournalEntry(Message message, String key) {
    byte[] data = message.getData() != null ? message.getData() : new byte[0];

    io.nats.client.impl.Headers headers = message.getHeaders();
    String timestampStr = headers != null ? getSingleHeader(headers, "timestamp") : null;
    Instant timestamp = timestampStr != null ? Instant.parse(timestampStr) : Instant.now();

    return new RawJournalEntry(
        String.valueOf(message.metaData().streamSequence()), key, data, timestamp);
  }

  private String getSingleHeader(io.nats.client.impl.Headers headers, String headerKey) {
    List<String> values = headers.get(headerKey);
    return values != null && !values.isEmpty() ? values.getFirst() : null;
  }
}
