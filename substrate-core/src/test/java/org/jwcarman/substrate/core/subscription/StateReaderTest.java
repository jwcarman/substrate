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
package org.jwcarman.substrate.core.subscription;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.jwcarman.codec.jackson.JacksonCodecFactory;
import org.jwcarman.substrate.NextResult;
import org.jwcarman.substrate.core.memory.notifier.InMemoryNotifier;
import org.jwcarman.substrate.core.notifier.DefaultNotifier;
import org.jwcarman.substrate.core.notifier.Notification;
import org.jwcarman.substrate.core.notifier.Notifier;
import org.jwcarman.substrate.core.notifier.NotifierSubscription;
import tools.jackson.databind.json.JsonMapper;

@DisplayNameGeneration(ReplaceUnderscores.class)
class StateReaderTest {

  private static final String KEY = "substrate:test:state";
  private static final Duration POLL = Duration.ofMillis(100);
  private static final Duration LONG = Duration.ofHours(1);
  private static final Duration SOON = Duration.ofSeconds(10);
  private static final Duration DELETION_WAIT = Duration.ofMillis(250);

  private final Source source = new Source();
  private final AtomicInteger subscribed = new AtomicInteger();
  private final Notifier notifier =
      new DefaultNotifier(
          new InMemoryNotifier(), new JacksonCodecFactory(JsonMapper.builder().build()));

  private volatile CountDownLatch subscribingHeld;
  private volatile CountDownLatch subscribingReached = new CountDownLatch(1);

  /** A backend with one key, whose reads can be counted, held and made to fail. */
  private static final class Source {
    private final AtomicInteger reads = new AtomicInteger();
    private volatile Observed<String> state = new Observed.Nothing<>();
    private volatile RuntimeException failure;
    private volatile Hold hold;

    private Observed<String> read(String key) {
      reads.incrementAndGet();
      if (failure != null) {
        throw failure;
      }
      Observed<String> found = state;
      Hold held = hold;
      if (held != null) {
        hold = null;
        held.reached.countDown();
        awaitLatch(held.released);
      }
      return found;
    }

    private void set(String value) {
      state = new Observed.Current<>(value);
    }

    private Hold holdNextRead() {
      hold = new Hold();
      return hold;
    }
  }

  /** Holds a read after it has looked at the store. */
  private static final class Hold {
    private final CountDownLatch reached = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);

    private void awaitReached() throws InterruptedException {
      assertThat(reached.await(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  private final class Subscriber {
    private final SingleSlotHandoff<String> handoff = new SingleSlotHandoff<>();
    private final Runnable leave;

    private Subscriber(StateReaders<String> readers, String lastSeen) {
      leave = readers.join(KEY, lastSeen, handoff);
    }

    private NextResult<String> next() {
      return handoff.poll(SOON);
    }

    private void assertGets(String value) {
      assertThat(next()).isEqualTo(new NextResult.Value<>(value));
    }

    private void assertQuiet() {
      assertThat(handoff.poll(POLL.multipliedBy(5))).isInstanceOf(NextResult.Timeout.class);
    }
  }

  @Test
  void subscribers_of_one_key_share_a_reader() {
    source.set("one");
    var readers = readers(POLL);
    var subscribers = join(readers, 50);
    subscribers.forEach(subscriber -> subscriber.assertGets("one"));
    pause(POLL);

    int before = source.reads.get();
    pause(POLL.multipliedBy(10));

    assertThat(readers.size()).isEqualTo(1);
    assertThat(subscribed).hasValue(1);
    assertThat(source.reads.get() - before).isBetween(1, 12);
  }

  @Test
  void a_change_costs_one_shared_read() {
    source.set("one");
    var subscribers = join(readers(LONG), 50);
    subscribers.forEach(subscriber -> subscriber.assertGets("one"));
    pause(POLL);
    int before = source.reads.get();

    source.set("two");
    notifier.notifyAtomChanged(KEY);

    subscribers.forEach(subscriber -> subscriber.assertGets("two"));
    assertThat(source.reads.get() - before).isBetween(1, 2);
  }

  @Test
  void an_unchanged_state_is_delivered_once() {
    source.set("one");
    var subscriber = join(readers(POLL));
    subscriber.assertGets("one");

    subscriber.assertQuiet();
  }

  @Test
  void the_state_passed_to_join_is_not_delivered() {
    source.set("one");
    var subscriber = new Subscriber(readers(POLL), "one");

    subscriber.assertQuiet();

    source.set("two");
    subscriber.assertGets("two");
  }

  @Test
  void a_read_from_before_joining_is_not_delivered() throws InterruptedException {
    source.set("one");
    var readers = readers(LONG);
    var held = source.holdNextRead();
    join(readers);
    held.awaitReached();
    source.set("two");
    var late = new Subscriber(readers, "two");

    held.released.countDown();

    late.assertQuiet();
  }

  @Test
  void joining_during_a_read_starts_another() throws InterruptedException {
    var readers = readers(LONG);
    var held = source.holdNextRead();
    join(readers);
    held.awaitReached();
    source.set("one");
    var late = join(readers);

    held.released.countDown();

    late.assertGets("one");
  }

  @Test
  void a_slow_subscriber_gets_the_newest_state() {
    var readers = readers(LONG);
    var slow = join(readers);
    var quick = join(readers);
    for (String value : List.of("one", "two", "three")) {
      source.set(value);
      notifier.notifyAtomChanged(KEY);
      quick.assertGets(value);
    }
    pause(POLL);

    slow.assertGets("three");
    slow.assertQuiet();
  }

  @Test
  void a_lost_notice_costs_one_interval() {
    var subscriber = join(readers(POLL));
    subscriber.assertQuiet();

    source.set("one");

    subscriber.assertGets("one");
  }

  @Test
  void an_uncollected_state_comes_before_the_end() {
    source.set("one");
    var readers = readers(POLL);
    var subscriber = join(readers);
    pause(POLL.multipliedBy(3));

    source.state = new Observed.Gone<>();
    await().atMost(SOON).until(() -> readers.size() == 0);
    pause(DELETION_WAIT.multipliedBy(2));

    subscriber.assertGets("one");
    assertThat(subscriber.next()).isInstanceOf(NextResult.Expired.class);
    await().atMost(SOON).until(() -> subscribed.get() == 0);
  }

  @Test
  void the_last_state_completes() {
    var readers = readers(LONG);
    var subscribers = join(readers, 5);

    source.state = new Observed.Last<>("only");
    notifier.notifyAtomChanged(KEY);

    subscribers.forEach(subscriber -> {
      subscriber.assertGets("only");
      assertThat(subscriber.next()).isInstanceOf(NextResult.Completed.class);
    });
    assertThat(readers.size()).isZero();
    await().atMost(SOON).until(() -> subscribed.get() == 0);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void a_late_subscriber_moves_on_after_an_end(boolean expired) throws InterruptedException {
    source.state = expired ? new Observed.Gone<>() : new Observed.Last<>("old");
    var readers = readers(LONG);
    var held = source.holdNextRead();
    var early = join(readers);
    held.awaitReached();
    source.set("new");
    var late = join(readers);

    held.released.countDown();

    if (!expired) {
      early.assertGets("old");
    }
    assertThat(early.next())
        .isInstanceOf(expired ? NextResult.Expired.class : NextResult.Completed.class);
    late.assertGets("new");
    source.set("newer");
    notifier.notifyAtomChanged(KEY);
    late.assertGets("newer");
    assertThat(readers.size()).isEqualTo(1);
  }

  @Test
  void cancelling_while_moving_leaves_no_reader() throws InterruptedException {
    var readers = readers(LONG);
    for (int i = 0; i < 2000; i++) {
      source.state = new Observed.Last<>("old");
      var held = source.holdNextRead();
      var early = join(readers);
      held.awaitReached();
      source.state = new Observed.Nothing<>();
      var late = join(readers);
      var cancelling = Thread.ofVirtual().start(late.leave);

      held.released.countDown();

      cancelling.join();
      early.leave.run();
    }
    await().atMost(SOON).until(() -> readers.size() == 0 && subscribed.get() == 0);
  }

  @Test
  void a_deletion_while_moving_is_not_an_expiry() throws InterruptedException {
    source.state = new Observed.Gone<>();
    var readers = readers(LONG);
    var held = source.holdNextRead();
    join(readers);
    held.awaitReached();
    var late = join(readers);
    subscribingReached = new CountDownLatch(1);
    subscribingHeld = new CountDownLatch(1);
    held.released.countDown();
    assertThat(subscribingReached.await(10, TimeUnit.SECONDS)).isTrue();

    notifier.notifyAtomDeleted(KEY);
    subscribingHeld.countDown();

    assertThat(late.next()).isInstanceOf(NextResult.Deleted.class);
  }

  @Test
  void a_deletion_ends_everyone() {
    var readers = readers(LONG);
    var subscribers = join(readers, 5);

    notifier.notifyAtomDeleted(KEY);

    subscribers.forEach(
        subscriber -> assertThat(subscriber.next()).isInstanceOf(NextResult.Deleted.class));
    await().atMost(SOON).until(() -> subscribed.get() == 0);
    source.set("again");
    join(readers).assertGets("again");
  }

  @Test
  void a_deletion_notice_after_the_read_is_not_an_expiry() {
    var timings = new ReaderTimings(LONG, LONG, LONG, SOON);
    var readers = readers(timings);
    var subscribers = join(readers, 2);
    subscribers.getFirst().assertQuiet();
    source.state = new Observed.Gone<>();
    notifier.notifyAtomChanged(KEY);
    await().atMost(SOON).until(() -> readers.size() == 0);

    notifier.notifyAtomDeleted(KEY);

    subscribers.forEach(
        subscriber -> assertThat(subscriber.next()).isInstanceOf(NextResult.Deleted.class));
    await().atMost(SOON).until(() -> subscribed.get() == 0);
  }

  @Test
  void other_notifications_do_not_cut_the_wait_for_a_deletion_short() {
    var readers = readers(new ReaderTimings(LONG, LONG, LONG, SOON));
    var subscriber = join(readers);
    subscriber.assertQuiet();
    source.state = new Observed.Gone<>();
    notifier.notifyAtomChanged(KEY);
    await().atMost(SOON).until(() -> readers.size() == 0);

    notifier.notifyAtomChanged(KEY);

    subscriber.assertQuiet();
    notifier.notifyAtomDeleted(KEY);
    assertThat(subscriber.next()).isInstanceOf(NextResult.Deleted.class);
  }

  @Test
  void accepts_times_too_long_to_count_in_nanoseconds() {
    var forever = ChronoUnit.FOREVER.getDuration();
    source.set("one");
    var subscriber = join(readers(new ReaderTimings(forever, forever, LONG, DELETION_WAIT)));
    subscriber.assertGets("one");
    subscriber.assertQuiet();
    assertThat(source.reads).hasValue(1);

    source.set("two");
    notifier.notifyAtomChanged(KEY);

    subscriber.assertGets("two");
  }

  @Test
  void a_short_outage_goes_unnoticed() {
    var subscriber = join(readers(POLL));
    subscriber.assertQuiet();
    source.failure = new IllegalStateException("down");
    int before = source.reads.get();
    await().atMost(SOON).until(() -> source.reads.get() > before);
    source.set("one");
    source.failure = null;

    subscriber.assertGets("one");
  }

  @Test
  void a_long_outage_ends_subscribers_one_by_one() {
    var readers = readers(new ReaderTimings(POLL, Duration.ofMillis(1500), LONG, DELETION_WAIT));
    source.failure = new IllegalStateException("down");
    var first = join(readers);
    pause(Duration.ofMillis(2000));
    var second = join(readers);

    assertThat(first.next()).isEqualTo(new NextResult.Errored<>(source.failure));
    source.set("one");
    source.failure = null;

    second.assertGets("one");
  }

  @Test
  void error_after_zero_ends_at_the_first_failure() {
    var readers = readers(new ReaderTimings(LONG, Duration.ZERO, LONG, DELETION_WAIT));
    source.failure = new IllegalStateException("down");

    var subscriber = join(readers);

    assertThat(subscriber.next()).isEqualTo(new NextResult.Errored<>(source.failure));
    assertThat(source.reads).hasValue(1);
    assertThat(readers.size()).isZero();
    await().atMost(SOON).until(() -> subscribed.get() == 0);
  }

  @Test
  void leaving_last_ends_the_reader() throws InterruptedException {
    var readers = readers(POLL);
    var held = source.holdNextRead();
    var subscribers = join(readers, 2);
    held.awaitReached();

    subscribers.forEach(subscriber -> subscriber.leave.run());

    assertThat(readers.size()).isZero();
    assertThat(subscribed).hasValue(0);
    held.released.countDown();
    pause(POLL);
    int before = source.reads.get();
    pause(POLL.multipliedBy(3));
    assertThat(source.reads).hasValue(before);
  }

  private StateReaders<String> readers(Duration pollInterval) {
    return readers(new ReaderTimings(pollInterval, LONG, LONG, DELETION_WAIT));
  }

  private StateReaders<String> readers(ReaderTimings timings) {
    return new StateReaders<>("test", source::read, this::subscribe, value -> value, timings);
  }

  private NotifierSubscription subscribe(String key, Consumer<Notification> consumer) {
    CountDownLatch held = subscribingHeld;
    if (held != null) {
      subscribingReached.countDown();
      awaitLatch(held);
    }
    NotifierSubscription real = notifier.subscribeToAtom(key, consumer);
    subscribed.incrementAndGet();
    return () -> {
      real.cancel();
      subscribed.decrementAndGet();
    };
  }

  private Subscriber join(StateReaders<String> readers) {
    return new Subscriber(readers, null);
  }

  private List<Subscriber> join(StateReaders<String> readers, int count) {
    List<Subscriber> joined = new ArrayList<>();
    IntStream.range(0, count).forEach(_ -> joined.add(join(readers)));
    return joined;
  }

  private static void pause(Duration duration) {
    await().pollDelay(duration).atMost(duration.plus(SOON)).until(() -> true);
  }

  private static void awaitLatch(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    }
  }
}
