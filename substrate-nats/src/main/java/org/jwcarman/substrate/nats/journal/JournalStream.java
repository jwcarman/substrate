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
import io.nats.client.PublishOptions;
import io.nats.client.PullSubscribeOptions;
import io.nats.client.PurgeOptions;
import io.nats.client.api.AckPolicy;
import io.nats.client.api.ConsumerConfiguration;
import io.nats.client.api.ConsumerInfo;
import io.nats.client.api.DeliverPolicy;
import io.nats.client.api.DiscardPolicy;
import io.nats.client.api.MessageInfo;
import io.nats.client.api.StorageType;
import io.nats.client.api.StreamConfiguration;
import io.nats.client.impl.Headers;
import io.nats.client.impl.NatsMessage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The stream that holds all journals, each on a subject of its own. This knows how to talk to NATS,
 * and nothing of what journals may do.
 */
final class JournalStream {

  private static final int STREAM_NOT_FOUND = 10059;
  private static final int STREAM_NAME_IN_USE = 10058;
  private static final int NO_MESSAGE_FOUND = 10037;

  /** Another message came first. A cluster has a code of its own for one that is on its way. */
  private static final Set<Integer> NOT_THE_LAST_SEQUENCE = Set.of(10071, 10164);

  private static final String EXPECTED_LAST_SEQUENCE = "Nats-Expected-Last-Subject-Sequence";

  private static final String ALL = ">";

  /** What failed, for the message of an error. */
  private static final String READ_FROM = "read from";

  private final JetStream jetStream;
  private final JetStreamManagement management;
  private final String name;
  private final String subjects;
  private final Duration timeout;
  private final int batchSize;

  /**
   * Creates the stream, or takes the one there is.
   *
   * @param maxMessages how many messages NATS keeps of each journal
   * @param timeout how long a message that NATS has may take to arrive
   * @param batchSize how many messages to ask for at a time
   */
  JournalStream(
      Connection connection, String name, long maxMessages, Duration timeout, int batchSize) {
    this.name = name;
    this.subjects = "substrate.journals." + name + ".";
    this.timeout = timeout;
    this.batchSize = Math.max(1, batchSize);
    try {
      this.jetStream = connection.jetStream();
      this.management = connection.jetStreamManagement();
    } catch (IOException e) {
      throw new UncheckedIOException("Failed to initialize NATS JetStream", e);
    }
    StreamConfiguration configuration = call("set up", () -> setUp(maxMessages));
    if (!configuration.getAllowMessageTtl()) {
      throw new IllegalStateException(
          "Journals need NATS Server 2.11 or later. This one is "
              + connection.getServerInfo().getVersion()
              + " and doesn't remove messages by their own TTL.");
    }
  }

  private StreamConfiguration setUp(long maxMessages)
      throws IOException, JetStreamApiException, InterruptedException {
    Optional<StreamConfiguration> existing = existing();
    if (existing.isEmpty()) {
      try {
        StreamConfiguration.Builder fresh =
            StreamConfiguration.builder().name(name).storageType(StorageType.File);
        return management.addStream(ours(fresh, maxMessages)).getConfiguration();
      } catch (JetStreamApiException e) {
        if (e.getApiErrorCode() != STREAM_NAME_IN_USE) {
          throw e;
        }
        existing = existing(); // Another node was faster.
      }
    }
    StreamConfiguration found = existing.orElseThrow();
    if (!found.getSubjects().equals(List.of(subjects + ALL))) {
      throw new IllegalStateException(
          "The NATS stream '"
              + name
              + "' is not one for journals of this version: it has the subjects "
              + found.getSubjects()
              + ". Set substrate.nats.journal.stream-name to another name, or remove the stream.");
    }
    return management
        .updateStream(ours(StreamConfiguration.builder(found), maxMessages))
        .getConfiguration();
  }

  /** Sets what journals rely on, and leaves the rest, such as replicas, to who runs NATS. */
  private StreamConfiguration ours(StreamConfiguration.Builder stream, long maxMessages) {
    return stream
        .subjects(subjects + ALL)
        .maxMessagesPerSubject(maxMessages)
        .maxMessages(-1)
        .maxAge(Duration.ZERO)
        .discardPolicy(DiscardPolicy.Old)
        .allowMessageTtl()
        .allowDirect(false) // Only the leader surely has the last message.
        .build();
  }

  private Optional<StreamConfiguration> existing()
      throws IOException, JetStreamApiException, InterruptedException {
    return unless(STREAM_NOT_FOUND, () -> management.getStreamInfo(name).getConfiguration());
  }

  /** The time by the clock of NATS. */
  Instant time() {
    return call("ask the time of", () -> management.getStreamInfo(name).getTimestamp().toInstant());
  }

  /** A journal's last message. */
  Optional<StoredMessage> last(String key) {
    String subject = subjectOf(key);
    return call(
        READ_FROM,
        () -> unless(NO_MESSAGE_FOUND, () -> stored(management.getLastMessage(name, subject))));
  }

  /** The message with a sequence, if NATS still has it. */
  Optional<StoredMessage> get(long sequence) {
    return call(
        READ_FROM,
        () -> unless(NO_MESSAGE_FOUND, () -> stored(management.getMessage(name, sequence))));
  }

  /**
   * Publishes a message, unless the journal's last one isn't the expected one.
   *
   * @param expectedLast the expected one's sequence, or 0 if there is none
   * @return the sequence, or nothing if NATS refused
   */
  OptionalLong publish(String key, JournalMessage message, long expectedLast) {
    PublishOptions.Builder options =
        PublishOptions.builder().expectedLastSubjectSequence(expectedLast);
    int seconds = secondsOf(message.serverTtl());
    if (seconds > 0) {
      options.messageTtlSeconds(seconds);
    }
    NatsMessage natsMessage =
        NatsMessage.builder()
            .subject(subjectOf(key))
            .headers(message.headers())
            .data(message.data())
            .build();
    return call(
        "publish to",
        () -> {
          try {
            return OptionalLong.of(jetStream.publish(natsMessage, options.build()).getSeqno());
          } catch (JetStreamApiException e) {
            if (NOT_THE_LAST_SEQUENCE.contains(e.getApiErrorCode())) {
              return OptionalLong.empty();
            }
            throw e;
          }
        });
  }

  /** NATS counts in whole seconds. */
  private static int secondsOf(Duration ttl) {
    long seconds = ttl.plusNanos(999_999_999).toSeconds();
    return seconds > Integer.MAX_VALUE ? 0 : (int) seconds;
  }

  /**
   * A journal's messages from one sequence to another, or only the first of them.
   *
   * @throws IllegalStateException if the last one is there, but doesn't arrive. The consumer can be
   *     on a replica that is behind.
   */
  List<StoredMessage> read(String key, long from, long to, int atMost) {
    List<StoredMessage> read = new ArrayList<>();
    long next = from;
    long began = System.nanoTime();
    while (true) {
      readInto(read, key, next, to, atMost);
      next = read.isEmpty() ? from : read.getLast().sequence() + 1;
      if (next > to || read.size() >= atMost || get(to).isEmpty()) {
        return read;
      }
      requireInTime(began);
    }
  }

  private void readInto(List<StoredMessage> read, String key, long from, long to, int atMost) {
    ConsumerConfiguration.Builder consumer =
        ConsumerConfiguration.builder()
            .deliverPolicy(DeliverPolicy.ByStartSequence)
            .startSequence(from);
    consume(
        subjectOf(key),
        consumer,
        message -> {
          StoredMessage stored = stored(message);
          if (stored.sequence() <= to) {
            read.add(stored);
          }
          return read.size() < atMost && stored.sequence() < to;
        });
  }

  /** The last message of every journal, by its subject and without the data. */
  Map<String, StoredMessage> lastOfEach() {
    ConsumerConfiguration.Builder consumer =
        ConsumerConfiguration.builder()
            .deliverPolicy(DeliverPolicy.LastPerSubject)
            .headersOnly(true);
    Map<String, StoredMessage> last = new HashMap<>();
    consume(
        subjects + ALL,
        consumer,
        message -> {
          last.put(message.getSubject(), stored(message));
          return true;
        });
    return last;
  }

  /** Removes a journal's messages before a sequence. */
  void purgeBefore(String subject, long sequence) {
    call(
        "purge",
        () ->
            management.purgeStream(
                name, PurgeOptions.builder().subject(subject).sequence(sequence).build()));
  }

  /** Passes on messages until there are no more just now, or no more are wanted. */
  private void consume(
      String subject, ConsumerConfiguration.Builder consumer, Predicate<Message> more) {
    ConsumerConfiguration configuration =
        consumer.filterSubject(subject).ackPolicy(AckPolicy.None).memStorage(true).build();
    call(
        READ_FROM,
        () -> {
          JetStreamSubscription subscription =
              jetStream.subscribe(
                  subject,
                  PullSubscribeOptions.builder().stream(name).configuration(configuration).build());
          try {
            consume(subscription, more);
          } finally {
            remove(subscription);
          }
          return null;
        });
  }

  private void consume(JetStreamSubscription subscription, Predicate<Message> more)
      throws IOException, JetStreamApiException, InterruptedException {
    if (subscription.getConsumerInfo().getNumPending() == 0) {
      return; // The client would log a warning if it asked for messages now.
    }
    long received = 0;
    long lastArrival = System.nanoTime();
    while (true) {
      subscription.pullNoWait(batchSize);
      for (int i = 0; i < batchSize; i++) {
        Message message = subscription.nextMessage(timeout);
        if (message == null) {
          ConsumerInfo consumer = subscription.getConsumerInfo();
          requireAllReceived(consumer, received);
          if (consumer.getNumPending() == 0) {
            return;
          }
          requireInTime(lastArrival);
          break; // More came after NATS had said that there were none.
        }
        received = message.metaData().consumerSequence();
        lastArrival = System.nanoTime();
        if (!more.test(message) || message.metaData().pendingCount() == 0) {
          return;
        }
      }
    }
  }

  /** The client answers in the same way when there is no message and when one is late. */
  private void requireAllReceived(ConsumerInfo consumer, long received) {
    if (consumer.getDelivered().getConsumerSequence() > received) {
      throw late();
    }
  }

  private void requireInTime(long lastArrival) {
    if (System.nanoTime() - lastArrival > timeout.toNanos()) {
      throw late();
    }
  }

  private IllegalStateException late() {
    return new IllegalStateException(
        "Failed to read from the NATS stream '" + name + "': no message came within " + timeout);
  }

  private void remove(JetStreamSubscription subscription) {
    String consumer = subscription.getConsumerName();
    subscription.unsubscribe();
    try {
      management.deleteConsumer(name, consumer);
    } catch (IOException | JetStreamApiException _) {
      // What was read is right all the same, and NATS removes an idle consumer by itself.
    }
  }

  private static StoredMessage stored(MessageInfo info) {
    return new StoredMessage(
        info.getSeq(),
        previous(info.getHeaders()),
        info.getTime().toInstant(),
        JournalMessage.from(info.getHeaders(), info.getData()));
  }

  private static StoredMessage stored(Message message) {
    return new StoredMessage(
        message.metaData().streamSequence(),
        previous(message.getHeaders()),
        message.metaData().timestamp().toInstant(),
        JournalMessage.from(message.getHeaders(), message.getData()));
  }

  private static long previous(Headers headers) {
    return Long.parseLong(headers.getFirst(EXPECTED_LAST_SEQUENCE));
  }

  /** The key as one token of a subject, different for every key. */
  String subjectOf(String key) {
    StringBuilder subject = new StringBuilder(subjects);
    for (byte b : key.getBytes(StandardCharsets.UTF_8)) {
      char c = (char) (b & 0xff);
      if ((c >= 'a' && c <= 'z')
          || (c >= 'A' && c <= 'Z')
          || (c >= '0' && c <= '9')
          || c == '-'
          || c == '_') {
        subject.append(c);
      } else {
        subject.append('%').append(String.format("%02X", (int) c));
      }
    }
    return subject.toString();
  }

  private interface Request<T> {
    T send() throws IOException, JetStreamApiException, InterruptedException;
  }

  private static <T> Optional<T> unless(int code, Request<T> request)
      throws IOException, JetStreamApiException, InterruptedException {
    try {
      return Optional.of(request.send());
    } catch (JetStreamApiException e) {
      if (e.getApiErrorCode() == code) {
        return Optional.empty();
      }
      throw e;
    }
  }

  private <T> T call(String what, Request<T> request) {
    String failed = "Failed to " + what + " the NATS stream '" + name + "'";
    try {
      return request.send();
    } catch (IOException e) {
      throw new UncheckedIOException(failed, e);
    } catch (JetStreamApiException e) {
      throw new IllegalStateException(failed, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(failed, e);
    }
  }
}
