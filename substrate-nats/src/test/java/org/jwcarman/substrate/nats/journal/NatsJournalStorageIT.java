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

import io.nats.client.Connection;
import io.nats.client.ErrorListener;
import io.nats.client.JetStreamApiException;
import io.nats.client.JetStreamManagement;
import io.nats.client.JetStreamSubscription;
import io.nats.client.Nats;
import io.nats.client.Options;
import io.nats.client.api.StreamConfiguration;
import io.nats.client.api.StreamInfoOptions;
import io.nats.client.api.Subject;
import io.nats.client.support.Status;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.nats.AbstractNatsIT;
import org.jwcarman.substrate.nats.NatsTestContainer;

/** What journals leave in NATS, and what becomes of them when NATS removes some of it. */
@DisplayNameGeneration(ReplaceUnderscores.class)
class NatsJournalStorageIT extends AbstractNatsIT {

  private static final Duration LONG = Duration.ofHours(1);
  private static final Duration NONE = Duration.ZERO;
  private static final Duration TIMEOUT = Duration.ofSeconds(2);

  private final String streamName = "storage-" + UUID.randomUUID();
  private JetStreamManagement management;
  private NatsJournalSpi journals;

  @BeforeEach
  void create_the_stream() throws IOException {
    management = connection.jetStreamManagement();
    journals = journals(100_000);
  }

  @AfterEach
  void remove_the_stream() throws IOException, JetStreamApiException {
    management.deleteStream(streamName);
  }

  private NatsJournalSpi journals(long maxMessages) {
    return new NatsJournalSpi(connection, "storage:", streamName, maxMessages, TIMEOUT, 100);
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class When_nats_removes_messages {

    @Test
    void a_completed_journal_stays_gone() {
      JournalRef journal = journals.create("completed", Duration.ofSeconds(3));
      journals.append(journal, new byte[] {1}, LONG);
      journals.complete(journal, Duration.ofSeconds(5));
      journals.complete(journal, Duration.ofSeconds(1));
      await().until(() -> journals.find("completed").isEmpty());

      assertStaysGone("completed", Duration.ofSeconds(6));
    }

    @Test
    void a_deleted_journal_stays_gone_without_the_purge() {
      JournalStream stream = new JournalStream(connection, streamName, 100_000, TIMEOUT, 100);
      journals.create("deleted", Duration.ofSeconds(2));
      StoredMessage last = stream.last("deleted").orElseThrow();

      stream.publish("deleted", last.thenDeleted(stream.time()), last.sequence());

      assertStaysGone("deleted", Duration.ofSeconds(4));
    }

    @Test
    void reads_go_on_past_a_missing_one() throws Exception {
      JournalRef journal = journals.create("missing", LONG);
      List<String> ids = append(journal, 5, LONG);
      management.deleteMessage(streamName, Long.parseLong(ids.get(3)));
      ids.remove(3);

      assertThat(ids(journals.readAfter(journal, "0"))).isEqualTo(ids);
      assertThat(ids(journals.readLast(journal, 3))).isEqualTo(ids.subList(1, 4));
    }

    @Test
    void entries_are_removed_after_their_ttl() {
      JournalRef journal = journals.create("entries", Duration.ofSeconds(2));
      append(journal, 20, Duration.ofSeconds(1));

      await().until(() -> messages("entries") == 0);
    }

    private void assertStaysGone(String key, Duration time) {
      await().during(time).atMost(time.plusSeconds(5)).until(() -> journals.find(key).isEmpty());
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Long_reads {

    @Test
    void return_more_than_a_thousand_entries() {
      JournalRef journal = journals.create("long", LONG);
      List<String> ids = append(journal, 2_500, LONG);

      assertThat(ids(journals.readLast(journal, Integer.MAX_VALUE))).isEqualTo(ids);
      assertThat(ids(journals.readLast(journal, 1_500))).isEqualTo(ids.subList(1_000, 2_500));
      assertThat(allAfter(journal, "0")).isEqualTo(ids);
    }

    @Test
    void go_past_thousands_of_expired_entries() {
      JournalRef journal = journals.create("expired", LONG);
      append(journal, 2_500, Duration.ofMillis(1));
      List<String> living = append(journal, 1, LONG);
      append(journal, 150, Duration.ofMillis(1));

      assertThat(ids(journals.readAfter(journal, "0"))).isEqualTo(living);
      assertThat(ids(journals.readLast(journal, 1))).isEqualTo(living);
    }

    @Test
    void do_not_end_early_without_an_error() {
      JournalStream stream = stream(Duration.ofMillis(300));
      JournalRef journal = journals.create("early", LONG);
      append(journal, 3, LONG);
      long elsewhere =
          Long.parseLong(append(journals.create("elsewhere", LONG), 1, LONG).getFirst());

      // As from a replica that is behind: the last message is there, but the consumer lacks it.
      assertThatExceptionOfType(IllegalStateException.class)
          .isThrownBy(() -> stream.read("early", 1, elsewhere, 1_000))
          .withMessageContaining("no message came");
    }

    @Test
    void leave_out_what_came_later() throws Exception {
      JournalRef journal = journals.create("later", LONG);
      List<Long> ids = append(journal, 4, LONG).stream().map(Long::parseLong).toList();
      management.deleteMessage(streamName, ids.get(2));

      assertThat(stream(TIMEOUT).read("later", ids.get(0), ids.get(2), 1_000))
          .extracting(StoredMessage::sequence)
          .containsExactly(ids.get(0), ids.get(1));
    }

    @Test
    void leave_no_consumers() throws Exception {
      JournalRef journal = journals.create("consumers", LONG);
      append(journal, 20, LONG);

      for (int i = 0; i < 20; i++) {
        assertThat(journals.readAfter(journal, "0")).hasSize(20);
      }

      assertThat(management.getStreamInfo(streamName).getStreamState().getConsumerCount()).isZero();
    }

    private List<String> allAfter(JournalRef journal, String position) {
      List<String> all = new ArrayList<>();
      List<String> read = ids(journals.readAfter(journal, position));
      while (!read.isEmpty()) {
        all.addAll(read);
        read = ids(journals.readAfter(journal, all.getLast()));
      }
      return all;
    }
  }

  @Test
  void similar_names_are_different_journals() {
    List<String> names = List.of("a:b", "a.b", "a-b", "a b", "a*", "a>", ">", "*", "ä", "%", "A:B");
    List<JournalRef> refs = names.stream().map(name -> journals.create(name, LONG)).toList();
    List<List<String>> ids = refs.stream().map(ref -> append(ref, 1, LONG)).toList();

    assertThat(refs.stream().map(ref -> ids(journals.readLast(ref, 10))).toList()).isEqualTo(ids);
  }

  @Test
  void a_sweep_removes_ended_journals_only() {
    JournalRef ended = journals.create("ended", Duration.ofMillis(200));
    append(ended, 3, NONE);
    JournalRef living = journals.create("living", LONG);
    append(living, 3, NONE);
    await().until(() -> journals.find("ended").isEmpty());

    assertThat(messages("ended")).isPositive();
    assertThat(journals.sweep(10)).isEqualTo(1);

    assertThat(messages("ended")).isZero();
    assertThat(journals.readLast(living, 10)).hasSize(3);
    assertThat(journals.sweep(10)).isZero();
  }

  @Test
  void a_sweep_of_an_empty_stream_logs_no_warning() throws Exception {
    AtomicInteger warnings = new AtomicInteger();
    ErrorListener listener =
        new ErrorListener() {
          @Override
          public void pullStatusWarning(
              Connection connection, JetStreamSubscription subscription, Status status) {
            warnings.incrementAndGet();
          }
        };
    Connection listening =
        Nats.connect(
            Options.builder()
                .server(NatsTestContainer.INSTANCE.url())
                .errorListener(listener)
                .build());
    try {
      NatsJournalSpi idle =
          new NatsJournalSpi(listening, "storage:", streamName, 100_000, TIMEOUT, 100);

      assertThat(idle.sweep(10)).isZero();
    } finally {
      listening.close();
    }

    assertThat(warnings).hasValue(0);
  }

  @Test
  void a_sweep_removes_no_more_journals_than_asked() {
    for (int i = 0; i < 5; i++) {
      append(journals.create("many-" + i, Duration.ofMillis(100)), 1, NONE);
    }
    await().until(() -> journals.find("many-4").isEmpty());

    assertThat(List.of(journals.sweep(3), journals.sweep(3), journals.sweep(3)))
        .containsExactly(3, 2, 0);
  }

  @Test
  void a_name_used_again_shows_nothing_of_before() {
    append(journals.create("again", Duration.ofMillis(200)), 3, NONE);
    await().until(() -> journals.find("again").isEmpty());

    JournalRef journal = journals.create("again", LONG);

    assertThat(journals.readLast(journal, 10)).isEmpty();
    assertThat(journals.readAfter(journal, "0")).isEmpty();
    assertThat(messages("again")).isEqualTo(1);
  }

  @Test
  void a_busy_journal_does_not_push_out_a_quiet_one() {
    NatsJournalSpi small = journals(10);
    JournalRef quiet = small.create("quiet", LONG);
    JournalRef busy = small.create("busy", LONG);
    append(quiet, 1, LONG);

    append(busy, 50, LONG);

    assertThat(small.readLast(quiet, 10)).hasSize(1);
    assertThat(small.readLast(busy, 100)).hasSize(10);
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class An_existing_stream {

    @Test
    void keeps_what_journals_do_not_need() throws Exception {
      StreamConfiguration before = management.getStreamInfo(streamName).getConfiguration();
      management.updateStream(
          StreamConfiguration.builder(before)
              .description("ours")
              .maxAge(Duration.ofDays(1))
              .maxBytes(1_000_000)
              .build());

      journals(500);

      StreamConfiguration after = management.getStreamInfo(streamName).getConfiguration();
      assertThat(after.getDescription()).isEqualTo("ours");
      assertThat(after.getMaxBytes()).isEqualTo(1_000_000);
      assertThat(after.getMaxAge()).isZero();
      assertThat(after.getMaxMsgsPerSubject()).isEqualTo(500);
    }

    @Test
    void of_an_earlier_version_is_refused() throws Exception {
      String old = "old-" + UUID.randomUUID();
      management.addStream(
          StreamConfiguration.builder().name(old).subjects("substrate." + old + ".>").build());

      assertThatExceptionOfType(IllegalStateException.class)
          .isThrownBy(() -> new NatsJournalSpi(connection, "storage:", old, 100_000, TIMEOUT, 100))
          .withMessageContaining(old)
          .withMessageContaining("substrate.nats.journal.stream-name");
      management.deleteStream(old);
    }
  }

  @Test
  void a_server_that_ignores_message_ttls_is_refused() throws Exception {
    try (NatsTestContainer server = new NatsTestContainer("2.10.29")) {
      server.start();
      Connection old = Nats.connect(server.url());
      try {
        assertThatExceptionOfType(IllegalStateException.class)
            .isThrownBy(
                () -> new NatsJournalSpi(old, "storage:", "journals", 100_000, TIMEOUT, 100))
            .withMessageContaining("NATS Server 2.11 or later")
            .withMessageContaining("2.10.29");
      } finally {
        old.close();
      }
    }
  }

  private JournalStream stream(Duration timeout) {
    return new JournalStream(connection, streamName, 100_000, timeout, 100);
  }

  private List<String> append(JournalRef journal, int count, Duration ttl) {
    return new ArrayList<>(
        IntStream.range(0, count)
            .mapToObj(_ -> journals.append(journal, new byte[] {1}, ttl))
            .toList());
  }

  private static List<String> ids(List<RawJournalEntry> read) {
    return read.stream().map(RawJournalEntry::id).toList();
  }

  private long messages(String key) {
    try {
      return management
          .getStreamInfo(
              streamName,
              StreamInfoOptions.filterSubjects("substrate.journals." + streamName + "." + key))
          .getStreamState()
          .getSubjects()
          .stream()
          .mapToLong(Subject::getCount)
          .sum();
    } catch (IOException | JetStreamApiException e) {
      throw new AssertionError(e);
    }
  }
}
