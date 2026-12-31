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
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.awaitility.Awaitility.await;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

import io.nats.client.Connection;
import io.nats.client.JetStream;
import io.nats.client.JetStreamApiException;
import io.nats.client.Message;
import io.nats.client.PublishOptions;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.journal.JournalCompletedException;
import org.jwcarman.substrate.journal.JournalExpiredException;
import org.jwcarman.substrate.nats.AbstractNatsIT;
import org.jwcarman.substrate.nats.NatsTestContainer;

/** A node remembers where its last append to a journal went, but others may have been there. */
@DisplayNameGeneration(ReplaceUnderscores.class)
class NatsJournalPositionsIT extends AbstractNatsIT {

  private static final Duration LONG = Duration.ofHours(1);
  private static final byte[] DATA = {1};

  private final String key = "positions-" + UUID.randomUUID();
  private Connection otherConnection;
  private NatsJournalSpi node;
  private NatsJournalSpi otherNode;

  @BeforeEach
  void start_two_nodes() throws Exception {
    otherConnection = NatsTestContainer.connect();
    node = node(connection);
    otherNode = node(otherConnection);
  }

  @AfterEach
  void stop_the_other_node() throws InterruptedException {
    otherConnection.close();
  }

  private static NatsJournalSpi node(Connection connection) {
    return new NatsJournalSpi(
        connection, "positions:", "positions", 100_000, Duration.ofSeconds(2), 100);
  }

  @Test
  void a_second_append_sends_one_request() {
    JournalRef journal = node.create(key, LONG);
    long before = connection.getStatistics().getOutMsgs();

    for (int i = 0; i < 100; i++) {
      node.append(journal, DATA, LONG);
    }

    assertThat(connection.getStatistics().getOutMsgs() - before).isLessThanOrEqualTo(110);
  }

  @Test
  void another_nodes_append_is_noticed() {
    JournalRef journal = node.create(key, LONG);
    List<String> ids = new ArrayList<>();

    for (int i = 0; i < 50; i++) {
      ids.add(node.append(journal, DATA, LONG));
      ids.add(otherNode.append(journal, DATA, LONG));
    }

    assertThat(node.readLast(journal, 200)).extracting(RawJournalEntry::id).isEqualTo(ids);
  }

  @Test
  void another_nodes_complete_is_noticed() {
    JournalRef journal = node.create(key, LONG);
    node.append(journal, DATA, LONG);

    otherNode.complete(journal, LONG);

    assertThatExceptionOfType(JournalCompletedException.class)
        .isThrownBy(() -> node.append(journal, DATA, LONG));
  }

  @Test
  void another_nodes_delete_is_noticed() {
    JournalRef journal = node.create(key, LONG);
    node.append(journal, DATA, LONG);

    otherNode.delete(journal);

    assertThatExceptionOfType(JournalExpiredException.class)
        .isThrownBy(() -> node.append(journal, DATA, LONG));
  }

  @Test
  void a_name_used_again_by_another_node_is_noticed() {
    JournalRef journal = node.create(key, LONG);
    node.append(journal, DATA, LONG);
    otherNode.delete(journal);
    JournalRef next = otherNode.create(key, LONG);

    assertThatExceptionOfType(JournalExpiredException.class)
        .isThrownBy(() -> node.append(journal, DATA, LONG));
    assertThat(node.readLast(next, 10)).isEmpty();
  }

  @Test
  void an_append_after_a_lost_answer_works() throws Exception {
    AtomicBoolean loseTheAnswer = new AtomicBoolean();
    NatsJournalSpi unlucky = node(losingAnswers(loseTheAnswer));
    JournalRef journal = unlucky.create(key, LONG);
    String first = unlucky.append(journal, DATA, LONG);

    loseTheAnswer.set(true);
    assertThatExceptionOfType(UncheckedIOException.class)
        .isThrownBy(() -> unlucky.append(journal, DATA, LONG));
    String third = unlucky.append(journal, DATA, LONG);

    assertThat(unlucky.readLast(journal, 10))
        .extracting(RawJournalEntry::id)
        .hasSize(3)
        .startsWith(first)
        .endsWith(third);
  }

  @Test
  void an_expired_journal_is_not_revived() {
    JournalRef journal = node.create(key, Duration.ofMillis(200));
    node.append(journal, DATA, LONG);
    await().until(() -> otherNode.find(key).isEmpty());

    assertThatExceptionOfType(JournalExpiredException.class)
        .isThrownBy(() -> node.append(journal, DATA, LONG));
    assertThat(node.find(key)).isEmpty();
  }

  /** NATS stores the message, but the node never learns of it. */
  private Connection losingAnswers(AtomicBoolean loseTheAnswer)
      throws IOException, JetStreamApiException {
    JetStream real = connection.jetStream();
    JetStream jetStream = mock(JetStream.class, delegatesTo(real));
    doAnswer(
            call -> {
              Object answer = real.publish(call.<Message>getArgument(0), call.getArgument(1));
              if (loseTheAnswer.getAndSet(false)) {
                throw new IOException("Timeout or no response waiting for NATS JetStream server");
              }
              return answer;
            })
        .when(jetStream)
        .publish(any(Message.class), any(PublishOptions.class));
    Connection unlucky = mock(Connection.class, delegatesTo(connection));
    doReturn(jetStream).when(unlucky).jetStream();
    return unlucky;
  }
}
