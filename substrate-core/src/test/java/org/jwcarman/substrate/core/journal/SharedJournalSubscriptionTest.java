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

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jwcarman.codec.Codec;
import org.jwcarman.codec.jackson.JacksonCodecFactory;
import org.jwcarman.substrate.BlockingSubscription;
import org.jwcarman.substrate.NextResult;
import org.jwcarman.substrate.core.lifecycle.ShutdownCoordinator;
import org.jwcarman.substrate.core.memory.notifier.InMemoryNotifier;
import org.jwcarman.substrate.core.notifier.DefaultNotifier;
import org.jwcarman.substrate.core.notifier.Notifier;
import org.jwcarman.substrate.core.subscription.ReaderTimings;
import org.jwcarman.substrate.core.transform.PayloadTransformer;
import org.jwcarman.substrate.journal.JournalEntry;
import org.jwcarman.substrate.journal.JournalExpiredException;
import org.jwcarman.substrate.journal.JournalNotFoundException;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.json.JsonMapper;

@DisplayNameGeneration(ReplaceUnderscores.class)
@ExtendWith(OutputCaptureExtension.class)
class SharedJournalSubscriptionTest {

  private static final String KEY = "substrate:journal:shared";
  private static final Duration TTL = Duration.ofMinutes(5);
  private static final Duration POLL = Duration.ofMillis(100);
  private static final Duration LONG = Duration.ofHours(1);
  private static final Duration SOON = Duration.ofSeconds(10);

  private final ControlledJournalSpi spi = new ControlledJournalSpi();
  private final Notifier notifier =
      new DefaultNotifier(
          new InMemoryNotifier(), new JacksonCodecFactory(JsonMapper.builder().build()));
  private final ShutdownCoordinator coordinator = new ShutdownCoordinator();

  private final JournalRef created = spi.create(KEY, TTL);

  @Test
  void accepts_times_too_long_to_count_in_nanoseconds() {
    var forever = ChronoUnit.FOREVER.getDuration();
    var journal = journal(new JournalReaders(spi, notifier, forever, forever));
    var subscription = journal.subscribe();
    pause(POLL);
    int before = spi.reads.get();
    pause(POLL.multipliedBy(5));
    assertThat(spi.reads).hasValue(before);

    journal.append("one", TTL);

    assertThat(subscription.next(SOON)).isInstanceOf(NextResult.Value.class);
  }

  @Test
  void idle_subscribers_share_their_reads() {
    var journal = journal(readers(POLL));
    journal.append("one", TTL);

    subscribe(200, journal::subscribe);

    assertThat(readsInTenIntervals()).isBetween(1, 12);
  }

  @Test
  void an_entry_appended_right_after_subscribe_arrives() {
    var journal = journal(readers(LONG));
    var other = journal.subscribe();

    for (int round = 0; round < 1_000; round++) {
      var subscription = journal.subscribe();
      String id = journal.append("round " + round, TTL);

      assertThat(nextId(subscription)).isEqualTo(id);
      assertThat(nextId(other)).isEqualTo(id);
      subscription.cancel();
    }
  }

  @Test
  void everyone_gets_everything_once_in_order() {
    int entries = 5_000;
    var journal = journal(spi, readers(POLL), 1024);
    var smallQueue = journal(spi, journal.readers(), 2);
    List<String> ids = new ArrayList<>();
    List<CompletableFuture<Void>> done = new ArrayList<>();
    try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
      for (int i = 0; i < entries; i++) {
        if (i % 250 == 0) {
          boolean slow = i % 1250 == 0;
          var handle = slow ? smallQueue.handle() : journal.handle();
          int kind = i / 250 % 4;
          int after = i == 0 ? 0 : ThreadLocalRandom.current().nextInt(i);
          int from = i;
          // Opened here, between two appends, so that what it should get is known exactly.
          var subscription =
              switch (kind) {
                case 0 -> handle.subscribe();
                case 1 -> handle.subscribeAfter(i == 0 ? null : ids.get(after));
                case 2 -> handle.subscribeLast(3);
                default -> handle.subscribeLast(Integer.MAX_VALUE);
              };
          int first =
              switch (kind) {
                case 0 -> from;
                case 1 -> i == 0 ? 0 : after + 1;
                case 2 -> Math.max(0, from - 3);
                default -> 0;
              };
          done.add(
              CompletableFuture.runAsync(
                  () -> expectExactly(subscription, ids, first, entries, slow), threads));
        }
        synchronized (ids) {
          ids.add(journal.handle().append("entry " + i, TTL));
        }
      }
      journal.handle().complete(TTL);
      done.forEach(CompletableFuture::join);
    }
    await().atMost(SOON).until(() -> journal.readers().size() == 0);
  }

  private static void expectExactly(
      BlockingSubscription<JournalEntry<String>> subscription,
      List<String> ids,
      int first,
      int entries,
      boolean slow) {
    List<String> received = new ArrayList<>();
    while (subscription.next(SOON) instanceof NextResult.Value<JournalEntry<String>>(var entry)) {
      received.add(entry.id());
      if (slow && received.size() % 100 == 0) {
        pause(Duration.ofMillis(5));
      }
    }
    synchronized (ids) {
      assertThat(received).containsExactlyElementsOf(ids.subList(first, entries));
    }
    assertThat(subscription.next(SOON)).isInstanceOf(NextResult.Completed.class);
  }

  @Test
  void the_last_entries_come_from_memory() {
    var journal = journal(readers(LONG));
    var subscriptions = subscribe(200, journal::subscribe);
    int before = spi.reads.get();

    String id = journal.append("last", TTL);
    journal.complete(TTL);

    for (var subscription : subscriptions) {
      assertThat(nextId(subscription)).isEqualTo(id);
      assertThat(subscription.next(SOON)).isInstanceOf(NextResult.Completed.class);
    }
    assertThat(spi.reads.get() - before).isLessThanOrEqualTo(10);
  }

  @Test
  void a_slow_subscriber_holds_up_nobody() {
    var setup = journal(spi, readers(LONG), 1);
    var slow = setup.handle().subscribe();
    var journal = journal(setup.readers());
    var other = journal.subscribe();

    for (int i = 0; i < 100; i++) {
      assertThat(journal.append("entry " + i, TTL)).isEqualTo(nextId(other));
    }

    assertThat(slow.isActive()).isTrue();
  }

  @Test
  void a_full_queue_does_not_block_a_deletion() {
    var journal = journal(spi, readers(LONG), 1).handle();
    var slow = journal.subscribe();
    String id = journal.append("one", TTL);
    journal.append("two", TTL);
    journal.append("three", TTL);
    pause(POLL);

    journal.delete();

    assertThat(nextId(slow)).isEqualTo(id);
    assertThat(slow.next(SOON)).isInstanceOf(NextResult.Deleted.class);
  }

  @Test
  void resuming_after_an_expired_entry_adds_no_reads() {
    var journal = journal(readers(POLL));
    String id = journal.append("gone", Duration.ofMillis(50));
    pause(POLL);

    subscribe(50, () -> journal.subscribeAfter(id));

    assertThat(readsInTenIntervals()).isBetween(1, 12);
  }

  @Test
  void a_malformed_id_is_rejected_at_once() {
    var readers = readers(POLL);
    var journal = journal(readers);

    assertThatIllegalArgumentException().isThrownBy(() -> journal.subscribeAfter("not-an-id"));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> journal.subscribeAfter("not-an-id", _ -> {}));
    assertThat(readers.size()).isZero();
  }

  @Test
  void one_failed_decoding_ends_one_subscription() {
    var readers = readers(LONG);
    var failing = new DefaultJournal<>(context(spi, readers, 10), created, codec(true));
    var journal = journal(readers);
    var unlucky = failing.subscribe();
    var lucky = journal.subscribe();

    String id = journal.append("one", TTL);

    assertThat(unlucky.next(SOON)).isInstanceOf(NextResult.Errored.class);
    assertThat(nextId(lucky)).isEqualTo(id);
  }

  @Test
  void a_failed_decoding_is_logged_without_content(CapturedOutput output) {
    var readers = readers(LONG);
    var failing = new DefaultJournal<>(context(spi, readers, 10), created, codec(true));
    var subscription = failing.subscribe();

    String id = failing.append("one", TTL);

    assertThat(subscription.next(SOON))
        .isInstanceOfSatisfying(
            NextResult.Errored.class,
            errored -> assertThat(errored.cause()).hasMessage("can't decode this"));
    await().atMost(SOON).until(() -> readers.size() == 0);
    assertThat(output)
        .contains(KEY, id, "IllegalArgumentException")
        .doesNotContain("can't decode this");
  }

  @Test
  void a_failed_read_is_logged_with_its_message(CapturedOutput output) {
    var journal = journal(new JournalReaders(spi, notifier, POLL, Duration.ZERO));
    spi.failWith(new IllegalStateException("connection refused"));

    var subscription = journal.subscribeAfter("0-0");

    assertThat(subscription.next(SOON)).isInstanceOf(NextResult.Errored.class);
    assertThat(output).contains(KEY, "connection refused");
  }

  @Test
  void a_failing_backend_goes_unnoticed_for_a_while() {
    var readers = readers(POLL);
    var journal = journal(readers);
    spi.failWith(new IllegalStateException("down"));
    var subscription = journal.subscribeAfter("0-0");
    await().atMost(SOON).until(() -> spi.reads.get() >= 2);

    spi.recover();
    String id = journal.append("one", TTL);

    assertThat(nextId(subscription)).isEqualTo(id);
  }

  @Test
  void a_backend_that_fails_from_the_start_ends_the_subscription_in_time() {
    var cause = new IllegalStateException("down");
    var journal = journal(new JournalReaders(spi, notifier, POLL, Duration.ofMillis(500)));
    spi.failWith(cause);

    var subscription = journal.subscribeAfter("0-0");

    assertThat(subscription.next(SOON)).isEqualTo(new NextResult.Errored<>(cause));
    assertThat(spi.reads).hasValueGreaterThan(1);
  }

  @Test
  void a_subscriber_ahead_of_the_journal_delays_nobody() {
    var journal = journal(readers(LONG));
    journal.append("zero", TTL);
    var ahead = journal.subscribeAfter("999999999-0");
    pause(Duration.ofMillis(300));
    var normal = journal.subscribe();
    pause(Duration.ofMillis(300));

    assertThat(journal.append("one", TTL)).isEqualTo(nextId(normal));
    ahead.cancel();
    assertThat(journal.append("two", TTL)).isEqualTo(nextId(normal));
  }

  @Test
  void a_new_subscriber_gets_nothing_from_before_it_subscribed() {
    var journal = journal(readers(LONG));
    var early = journal.subscribe();
    pause(POLL);
    String expiring = journal.append("expiring", Duration.ofMillis(50));
    assertThat(nextId(early)).isEqualTo(expiring);
    pause(POLL);

    var late = journal.subscribe();

    String id = journal.append("one", TTL);
    assertThat(nextId(late)).isEqualTo(id);
  }

  @Test
  void subscribing_to_the_last_entries_leaves_out_expired_ones() {
    var journal = journal(readers(LONG));
    var early = journal.subscribe();
    pause(POLL);
    String expiring = journal.append("expiring", Duration.ofMillis(50));
    assertThat(nextId(early)).isEqualTo(expiring);
    pause(POLL);

    var late = journal.subscribeLast(5);

    String id = journal.append("one", TTL);
    assertThat(nextId(late)).isEqualTo(id);
  }

  @Test
  void an_old_failure_does_not_shorten_a_new_outage() {
    var timings =
        new ReaderTimings(
            LONG, Duration.ofSeconds(2), Duration.ofMillis(100), Duration.ofMillis(250));
    var readers = new JournalReaders(spi, notifier, timings);
    var journal = journal(readers);
    spi.failWith(new IllegalStateException("first"));
    var slow = journal(spi, readers, 1).handle().subscribeAfter("0-0");
    await().atMost(SOON).until(() -> spi.reads.get() >= 1);
    spi.recover();
    journal.subscribeAfter("0-0"); // Seeds the reader, which from then on serves the slow one too.
    pause(Duration.ofMillis(2500));
    // Two rounds, each of which the reader drops before the slow one has taken it.
    for (int i = 0; i < 6; i++) {
      journal.append("entry " + i, TTL);
      pause(Duration.ofMillis(150));
    }
    spi.failWith(new IllegalStateException("second"));
    int before = spi.reads.get();

    for (int i = 0; i < 2; i++) {
      assertThat(slow.next(SOON)).isInstanceOf(NextResult.Value.class);
    }
    await().atMost(SOON).until(() -> spi.reads.get() > before);
    pause(POLL);
    spi.recover();

    assertThat(slow.next(SOON)).isInstanceOf(NextResult.Value.class);
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Every_way_of_leaving_frees_the_reader {

    private final JournalReaders readers = readers(POLL);
    private final DefaultJournal<String> journal = journal(readers);

    @Test
    void cancel() {
      expectReleaseAfter(BlockingSubscription::cancel);
    }

    @Test
    void completion() {
      expectReleaseAfter(_ -> journal.complete(TTL));
    }

    @Test
    void expiry() {
      expectReleaseAfter(_ -> spi.delete(created));
    }

    @Test
    void deletion() {
      expectReleaseAfter(_ -> journal.delete());
    }

    @Test
    void shutdown() {
      expectReleaseAfter(_ -> coordinator.stop());
    }

    @Test
    void an_interrupted_next() {
      expectReleaseAfter(subscription -> {
        Thread.currentThread().interrupt();
        subscription.next(SOON);
        assertThat(Thread.interrupted()).isTrue();
      });
    }

    @Test
    void a_failed_decoding() {
      var failing = new DefaultJournal<>(context(spi, readers, 10), created, codec(true));
      failing.subscribe();
      assertThat(readers.size()).isEqualTo(1);

      journal.append("one", TTL);

      await().atMost(SOON).until(() -> readers.size() == 0);
    }

    private void expectReleaseAfter(Consumer<BlockingSubscription<JournalEntry<String>>> end) {
      var subscription = journal.subscribe();
      assertThat(readers.size()).isEqualTo(1);

      end.accept(subscription);

      await().atMost(SOON).until(() -> readers.size() == 0);
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class A_name_that_is_used_again {

    private final JournalReaders readers = readers(LONG);
    private final DefaultJournal<String> old = journal(readers);

    @Test
    void an_old_handle_does_not_touch_the_new_journal() {
      var current = replaced();

      assertThatExceptionOfType(JournalExpiredException.class)
          .isThrownBy(() -> old.append("old", TTL));
      assertThatExceptionOfType(JournalExpiredException.class).isThrownBy(() -> old.complete(TTL));
      assertThatExceptionOfType(JournalExpiredException.class).isThrownBy(old::subscribe);
      old.delete();

      String id = current.append("new", TTL);
      assertThat(nextId(current.subscribeLast(10))).isEqualTo(id);
    }

    @Test
    void an_old_subscription_ends_without_an_entry_of_the_new_journal() {
      var polling = journal(readers(POLL));
      String before = polling.append("old", TTL);
      var subscription = polling.subscribeLast(1);
      assertThat(nextId(subscription)).isEqualTo(before);

      replaced().append("new", TTL);

      assertThat(subscription.next(SOON)).isInstanceOf(NextResult.Expired.class);
    }

    @Test
    void a_late_deletion_notice_spares_the_new_journal() {
      var current = replaced();
      var subscription = current.subscribe();

      notifier.notifyJournalDeleted(created.channel());

      assertThat(subscription.next(Duration.ofMillis(200))).isInstanceOf(NextResult.Timeout.class);
      String id = current.append("new", TTL);
      assertThat(nextId(subscription)).isEqualTo(id);
    }

    @Test
    void old_and_new_subscribers_have_readers_of_their_own() throws InterruptedException {
      String id = old.append("old", TTL);
      // The old reader ends once it finds its journal gone, so it is kept from finding out.
      var hold = spi.holdNextRead();
      old.subscribeAfter(id);
      assertThat(hold.reached.await(10, TimeUnit.SECONDS)).isTrue();

      replaced().subscribe();

      assertThat(readers.size()).isEqualTo(2);
      hold.release();
    }

    @Test
    void a_connected_handle_finds_a_journal_that_is_created_later() {
      spi.delete(created);
      var connected = new DefaultJournal<>(context(spi, readers, 10), KEY, codec(false));
      assertThatExceptionOfType(JournalNotFoundException.class)
          .isThrownBy(() -> connected.append("too early", TTL));
      assertThatExceptionOfType(JournalNotFoundException.class).isThrownBy(connected::subscribe);

      spi.create(KEY, TTL);

      String id = connected.append("one", TTL);
      assertThat(nextId(connected.subscribeLast(1))).isEqualTo(id);
    }

    /** Deletes the journal without a notice, and creates another one with its name. */
    private DefaultJournal<String> replaced() {
      spi.delete(created);
      var current = spi.create(KEY, TTL);
      return new DefaultJournal<>(context(spi, readers, 10), current, codec(false));
    }
  }

  private int readsInTenIntervals() {
    int before = spi.reads.get();
    pause(POLL.multipliedBy(10));
    return spi.reads.get() - before;
  }

  /** Opens subscriptions and waits until they have read what they need to. */
  private List<BlockingSubscription<JournalEntry<String>>> subscribe(int count, Opening opening) {
    var subscriptions = IntStream.range(0, count).mapToObj(_ -> opening.open()).toList();
    pause(Duration.ofMillis(500));
    return subscriptions;
  }

  private interface Opening {
    BlockingSubscription<JournalEntry<String>> open();
  }

  private static String nextId(BlockingSubscription<JournalEntry<String>> subscription) {
    return switch (subscription.next(SOON)) {
      case NextResult.Value<JournalEntry<String>>(var entry) -> entry.id();
      case NextResult<JournalEntry<String>> other -> other.toString();
    };
  }

  private static void pause(Duration duration) {
    await().pollDelay(duration).atMost(duration.plus(SOON)).until(() -> true);
  }

  private JournalReaders readers(Duration pollInterval) {
    return new JournalReaders(spi, notifier, pollInterval, LONG);
  }

  private DefaultJournal<String> journal(JournalReaders readers) {
    return journal(spi, readers, 1024).handle();
  }

  private record Setup(DefaultJournal<String> handle, JournalReaders readers) {}

  private Setup journal(JournalSpi backend, JournalReaders readers, int queueCapacity) {
    return new Setup(
        new DefaultJournal<>(context(backend, readers, queueCapacity), created, codec(false)),
        readers);
  }

  private JournalContext context(JournalSpi backend, JournalReaders readers, int queueCapacity) {
    var limits =
        new JournalLimits(
            queueCapacity,
            JournalLimits.DEFAULT_MAX_INACTIVITY_TTL,
            JournalLimits.DEFAULT_MAX_ENTRY_TTL,
            JournalLimits.DEFAULT_MAX_RETENTION_TTL);
    return new JournalContext(
        backend, PayloadTransformer.IDENTITY, notifier, limits, readers, coordinator);
  }

  private static Codec<String> codec(boolean failing) {
    return new Codec<>() {
      @Override
      public byte[] encode(String value) {
        return value.getBytes(UTF_8);
      }

      @Override
      public String decode(byte[] bytes) {
        if (failing) {
          throw new IllegalArgumentException("can't decode this");
        }
        return new String(bytes, UTF_8);
      }
    };
  }
}
