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
import static org.awaitility.Awaitility.await;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;
import org.jwcarman.codec.jackson.JacksonCodecFactory;
import org.jwcarman.substrate.NextResult;
import org.jwcarman.substrate.core.journal.JournalReader.Look;
import org.jwcarman.substrate.core.journal.JournalReader.Member;
import org.jwcarman.substrate.core.memory.notifier.InMemoryNotifier;
import org.jwcarman.substrate.core.notifier.DefaultNotifier;
import org.jwcarman.substrate.core.notifier.Notification;
import org.jwcarman.substrate.core.notifier.Notifier;
import org.jwcarman.substrate.core.notifier.NotifierSubscription;
import org.jwcarman.substrate.core.subscription.ReaderTimings;
import org.jwcarman.substrate.core.subscription.SingleSlotHandoff;
import tools.jackson.databind.json.JsonMapper;

@DisplayNameGeneration(ReplaceUnderscores.class)
class JournalReaderTest {

  private static final String KEY = "substrate:journal:shared";
  private static final Duration TTL = Duration.ofMinutes(5);
  private static final Duration POLL = Duration.ofMillis(100);
  private static final Duration LONG = Duration.ofHours(1);
  private static final Duration SOON = Duration.ofSeconds(10);

  private final ControlledJournalSpi spi = new ControlledJournalSpi();
  private final CountingNotifier notifier = new CountingNotifier();

  private JournalRef journal;

  @BeforeEach
  void create_the_journal() {
    journal = spi.create(KEY, TTL);
  }

  @Test
  void members_of_one_key_share_a_reader() {
    var readers = readers(POLL);
    List<Subscriber> subscribers = join(readers, 50);
    subscribers.getFirst().seed();
    awaitReads(1);

    int before = spi.reads.get();
    pause(POLL.multipliedBy(10));

    assertThat(readers.size()).isEqualTo(1);
    assertThat(spi.reads.get() - before).isBetween(1, 12);
  }

  @Test
  void an_append_costs_one_shared_read() {
    var readers = readers(LONG);
    List<Subscriber> subscribers = join(readers, 50);
    subscribers.getFirst().seed();
    awaitReads(1);
    int before = spi.reads.get();

    String id = append("one");
    notifier.notifyJournalChanged(journal.channel());

    subscribers.forEach(subscriber -> assertThat(subscriber.nextIds()).containsExactly(id));
    assertThat(spi.reads.get() - before).isBetween(1, 2);
  }

  @Test
  void a_reader_does_not_read_before_it_is_seeded() {
    var readers = readers(POLL);
    var subscriber = join(readers);

    pause(POLL.multipliedBy(3));

    assertThat(spi.reads).hasValue(0);
    assertThat(subscriber.look()).isInstanceOf(Look.Elsewhere.class);
  }

  @Test
  void only_the_first_caught_up_member_seeds_it() {
    var readers = readers(LONG);
    var first = join(readers);
    var second = join(readers);

    assertThat(first.member.seed(null)).isTrue();
    assertThat(second.member.seed("7-0")).isFalse();
    assertThat(second.look()).isInstanceOf(Look.CaughtUp.class);
  }

  @Test
  void a_lost_notification_costs_one_interval() {
    var subscriber = join(readers(POLL));
    subscriber.seed();
    awaitReads(1);

    String id = append("one");

    assertThat(subscriber.nextIds()).containsExactly(id);
  }

  @Test
  void an_entry_published_before_the_wait_ends_it() throws InterruptedException {
    var subscriber = join(readers(LONG));
    subscriber.seed();
    awaitReads(1);
    long seen = subscriber.member.publications();

    append("one");
    notifier.notifyJournalChanged(journal.channel());
    await().atMost(SOON).until(() -> subscriber.member.publications() != seen);

    subscriber.member.await(seen, LONG);
    assertThat(subscriber.look()).isInstanceOf(Look.Entries.class);
  }

  @Test
  void the_run_empties_with_a_long_interval() {
    var timings = new ReaderTimings(LONG, LONG, Duration.ofMillis(500), Duration.ofMillis(250));
    var subscriber = join(new JournalReaders(spi, notifier, timings));
    subscriber.seed();
    awaitReads(1);
    append("one");
    notifier.notifyJournalChanged(journal.channel());
    subscriber.nextIds();
    subscriber.position = null;
    int before = spi.reads.get();

    await().atMost(SOON).until(() -> subscriber.look() instanceof Look.Elsewhere);

    assertThat(spi.reads).hasValue(before);
  }

  @Test
  void leaving_last_ends_the_reader() {
    var readers = readers(POLL);
    var first = join(readers);
    var second = join(readers);
    first.seed();
    awaitReads(1);

    first.member.leave();
    first.member.leave();
    assertThat(readers.size()).isEqualTo(1);
    assertThat(notifier.open).hasValue(1);

    second.member.leave();
    assertThat(readers.size()).isZero();
    assertThat(notifier.open).hasValue(0);
    pause(POLL);
    int before = spi.reads.get();
    pause(POLL.multipliedBy(3));
    assertThat(spi.reads).hasValue(before);
  }

  @Test
  void leaving_during_a_read_frees_the_key() throws InterruptedException {
    var readers = readers(POLL);
    var first = join(readers);
    var hold = spi.holdNextRead();
    first.seed();
    hold.reached.await();

    first.member.leave();

    assertThat(readers.size()).isZero();
    var second = join(readers);
    second.seed();
    String id = append("one");
    assertThat(second.nextIds()).containsExactly(id);
    hold.release();
  }

  @Test
  void joining_while_the_last_one_leaves() {
    var readers = readers(LONG);
    var leaving = join(readers);
    String last = append("before");
    for (int round = 0; round < 2_000; round++) {
      var previous = leaving;
      var left = CompletableFuture.runAsync(previous.member::leave);
      var joined = join(readers);
      joined.position = last;
      joined.seed();
      left.join();

      last = append("round " + round);
      notifier.notifyJournalChanged(journal.channel());

      assertThat(joined.nextIds()).containsExactly(last);
      leaving = joined;
    }
    assertThat(readers.size()).isEqualTo(1);
  }

  @Test
  void late_members_survive_an_expiry() throws InterruptedException {
    var readers = readers(LONG);
    var early = join(readers);
    spi.delete(journal);
    var hold = spi.holdNextRead();
    early.seed();
    hold.reached.await();

    var late = join(readers);
    journal = spi.create(KEY, TTL);
    hold.release();

    assertThat(early.end()).isInstanceOf(NextResult.Expired.class);
    await().atMost(SOON).until(() -> late.look() instanceof Look.GivenUp);
    late.rejoin(readers);
    String id = append("one");
    late.seed();
    assertThat(late.nextIds()).containsExactly(id);
    assertThat(late.isOpen()).isTrue();
  }

  @Test
  void late_members_survive_a_completion() throws InterruptedException {
    var readers = readers(LONG);
    var early = join(readers);
    String id = append("last");
    spi.complete(journal, TTL);
    var hold = spi.holdNextRead();
    early.seed();
    hold.reached.await();

    var late = join(readers);
    hold.release();

    assertThat(early.nextIds()).containsExactly(id);
    await()
        .atMost(SOON)
        .until(() -> early.look() instanceof Look.Completed(boolean caughtUp) && caughtUp);
    await().atMost(SOON).until(() -> late.look() instanceof Look.GivenUp);
    assertThat(readers.size()).isZero();
  }

  @Test
  void a_member_the_run_does_not_reach_reads_on_after_the_completion() {
    var readers = readers(LONG);
    var behind = join(readers);
    var first = join(readers);
    append("one");
    first.position = append("two");
    spi.complete(journal, TTL);

    first.seed();

    await()
        .atMost(SOON)
        .until(() -> behind.look() instanceof Look.Completed(boolean caughtUp) && !caughtUp);
  }

  @Test
  void a_member_behind_an_empty_run_moves_its_start_back() {
    var readers = readers(LONG);
    var ahead = join(readers);
    var normal = join(readers);
    normal.position = append("zero");
    ahead.position = "999-0";
    ahead.seed();
    awaitReads(1);

    assertThat(normal.member.seed(normal.position)).isTrue();

    assertThat(normal.look()).isInstanceOf(Look.CaughtUp.class);
    assertThat(ahead.look()).isInstanceOf(Look.CaughtUp.class);
    String id = append("one");
    notifier.notifyJournalChanged(journal.channel());
    assertThat(normal.nextIds()).containsExactly(id);
  }

  @Test
  void moving_the_start_back_during_the_last_read_loses_nothing() throws InterruptedException {
    var readers = readers(LONG);
    var ahead = join(readers);
    var normal = join(readers);
    normal.position = append("zero");
    ahead.position = "999-0";
    var firstRead = spi.holdNextRead();
    ahead.seed();
    firstRead.reached.await();
    String id = append("one");
    spi.complete(journal, TTL);
    var lastRead = spi.holdNextRead();
    firstRead.release();
    lastRead.reached.await();

    normal.seed();
    lastRead.release();

    assertThat(normal.nextIds()).containsExactly(id);
    await()
        .atMost(SOON)
        .until(() -> normal.look() instanceof Look.Completed(boolean caughtUp) && caughtUp);
  }

  @Test
  void a_second_joiner_waits_for_the_notifier_subscription() throws InterruptedException {
    var reached = new CountDownLatch(1);
    var released = new CountDownLatch(1);
    var held =
        (Notifier)
            Proxy.newProxyInstance(
                getClass().getClassLoader(),
                new Class<?>[] {Notifier.class},
                (_, method, arguments) -> {
                  if (method.getName().equals("subscribeToJournal")) {
                    reached.countDown();
                    released.await();
                  }
                  return method.invoke(notifier, arguments);
                });
    var readers = new JournalReaders(spi, held, LONG, LONG);
    var first = Thread.ofVirtual().start(() -> join(readers));
    reached.await();
    var second = Thread.ofVirtual().start(() -> join(readers));

    assertThat(second.join(POLL.multipliedBy(3))).isFalse();
    released.countDown();

    assertThat(second.join(SOON)).isTrue();
    assertThat(first.join(SOON)).isTrue();
  }

  @Test
  void a_deletion_ends_everyone_and_frees_the_key() {
    var readers = readers(LONG);
    var first = join(readers);
    var second = join(readers);
    first.seed();
    awaitReads(1);

    spi.delete(journal);
    notifier.notifyJournalDeleted(journal.channel());
    assertThat(readers.size()).isZero();
    journal = spi.create(KEY, TTL);

    var third = join(readers);
    String id = append("one");
    third.seed();
    assertThat(third.nextIds()).containsExactly(id);
    assertThat(first.end()).isInstanceOf(NextResult.Deleted.class);
    assertThat(second.end()).isInstanceOf(NextResult.Deleted.class);
    assertThat(third.isOpen()).isTrue();
  }

  @Test
  void a_deletion_notice_after_the_read_is_not_an_expiry() {
    var readers = readers(POLL);
    var first = join(readers);
    var second = join(readers);
    first.seed();
    awaitReads(1);

    spi.delete(journal);
    await().atMost(SOON).until(() -> readers.size() == 0);
    notifier.notifyJournalDeleted(journal.channel());

    assertThat(first.end()).isInstanceOf(NextResult.Deleted.class);
    assertThat(second.end()).isInstanceOf(NextResult.Deleted.class);
  }

  @Test
  void a_short_outage_goes_unnoticed() {
    var subscriber = join(readers(POLL));
    subscriber.seed();
    awaitReads(1);
    spi.failWith(new IllegalStateException("down"));
    awaitReads(spi.reads.get() + 1);

    spi.recover();
    String id = append("one");

    assertThat(subscriber.nextIds()).containsExactly(id);
    assertThat(subscriber.isOpen()).isTrue();
  }

  @Test
  void a_notice_during_the_read_that_ends_an_outage_counts() throws InterruptedException {
    var timings = new ReaderTimings(LONG, LONG, LONG, Duration.ofMillis(250));
    var subscriber = join(new JournalReaders(spi, notifier, timings));
    spi.failWith(new IllegalStateException("down"));
    subscriber.seed();
    awaitReads(1);
    spi.recover();
    var hold = spi.holdNextRead();
    hold.reached.await();

    String id = append("one");
    notifier.notifyJournalChanged(journal.channel());
    hold.release();

    assertThat(subscriber.nextIds()).containsExactly(id);
  }

  @Test
  void a_long_outage_ends_subscribers_one_by_one() {
    var timings = new ReaderTimings(POLL, Duration.ofMillis(1500), LONG, Duration.ofMillis(250));
    var readers = new JournalReaders(spi, notifier, timings);
    var first = join(readers);
    first.seed();
    awaitReads(1);
    var cause = new IllegalStateException("down");
    int before = spi.reads.get();
    spi.failWith(cause);
    awaitReads(before + 1);
    pause(Duration.ofSeconds(2));

    var second = join(readers);
    second.position = first.position;

    assertThat(first.end()).isEqualTo(new NextResult.Errored<>(cause));
    assertThat(second.isOpen()).isTrue();
    spi.recover();
    String id = append("one");
    assertThat(second.nextIds()).containsExactly(id);
  }

  @Test
  void error_after_zero_ends_at_the_first_failure() {
    var timings = new ReaderTimings(LONG, Duration.ZERO, LONG, Duration.ofMillis(250));
    var readers = new JournalReaders(spi, notifier, timings);
    var subscriber = join(readers);
    var cause = new IllegalStateException("down");
    spi.failWith(cause);

    subscriber.seed();

    assertThat(subscriber.end()).isEqualTo(new NextResult.Errored<>(cause));
    assertThat(readers.size()).isZero();
    assertThat(spi.reads).hasValue(1);
  }

  @Test
  void a_reader_that_dies_ends_its_members() {
    var readers = readers(LONG);
    var subscriber = join(readers);
    var cause = new AssertionError("a bug");
    spi.dieWith(cause);

    subscriber.seed();

    assertThat(subscriber.end()).isEqualTo(new NextResult.Errored<>(cause));
    assertThat(readers.size()).isZero();
  }

  @Test
  void a_reader_that_cannot_subscribe_to_the_notifier_ends_its_members() {
    var readers = readers(LONG);
    notifier.failure = new IllegalStateException("no connection");

    var subscriber = join(readers);

    assertThat(subscriber.end()).isEqualTo(new NextResult.Errored<>(notifier.failure));
    assertThat(readers.size()).isZero();
  }

  private JournalReaders readers(Duration pollInterval) {
    return new JournalReaders(
        spi, notifier, new ReaderTimings(pollInterval, LONG, LONG, Duration.ofMillis(250)));
  }

  private String append(String value) {
    return spi.append(journal, value.getBytes(UTF_8), TTL);
  }

  private void awaitReads(int count) {
    await().atMost(SOON).until(() -> spi.reads.get() >= count);
  }

  private static void pause(Duration duration) {
    await().pollDelay(duration).atMost(duration.plus(SOON)).until(() -> true);
  }

  private Subscriber join(JournalReaders readers) {
    return new Subscriber(readers);
  }

  private List<Subscriber> join(JournalReaders readers, int count) {
    return IntStream.range(0, count).mapToObj(_ -> join(readers)).toList();
  }

  private final class Subscriber {
    private final SingleSlotHandoff<String> handoff = new SingleSlotHandoff<>();
    private Member member;
    private String position;

    Subscriber(JournalReaders readers) {
      member = readers.join(journal, handoff);
    }

    void rejoin(JournalReaders readers) {
      member = readers.join(journal, handoff);
    }

    void seed() {
      member.seed(position);
    }

    Look look() {
      return member.look(position);
    }

    /**
     * Takes what comes next. Waits on the reader itself, as a real subscriber does, rather than by
     * polling.
     */
    List<String> nextIds() {
      long deadline = System.nanoTime() + SOON.toNanos();
      while (deadline - System.nanoTime() > 0) {
        long seen = member.publications();
        if (look() instanceof Look.Entries(List<RawJournalEntry> entries)) {
          position = entries.getLast().id();
          return entries.stream().map(RawJournalEntry::id).toList();
        }
        waitForNews(seen, Duration.ofNanos(deadline - System.nanoTime()));
      }
      throw new AssertionError("No entries came");
    }

    private void waitForNews(long seen, Duration atMost) {
      try {
        member.await(seen, atMost);
      } catch (InterruptedException e) {
        throw new IllegalStateException(e);
      }
    }

    NextResult<String> end() {
      return handoff.poll(SOON);
    }

    boolean isOpen() {
      return handoff.poll(Duration.ZERO) instanceof NextResult.Timeout;
    }
  }

  /** The real notifier, counting its open journal subscriptions. */
  private static final class CountingNotifier implements Notifier {
    private final Notifier delegate =
        new DefaultNotifier(
            new InMemoryNotifier(), new JacksonCodecFactory(JsonMapper.builder().build()));
    private final AtomicInteger open = new AtomicInteger();
    private volatile RuntimeException failure;

    @Override
    public NotifierSubscription subscribeToJournal(String key, Consumer<Notification> handler) {
      if (failure != null) {
        throw failure;
      }
      var subscription = delegate.subscribeToJournal(key, handler);
      open.incrementAndGet();
      return () -> {
        subscription.cancel();
        open.decrementAndGet();
      };
    }

    @Override
    public void notifyAtomChanged(String key) {
      delegate.notifyAtomChanged(key);
    }

    @Override
    public void notifyAtomDeleted(String key) {
      delegate.notifyAtomDeleted(key);
    }

    @Override
    public void notifyJournalChanged(String key) {
      delegate.notifyJournalChanged(key);
    }

    @Override
    public void notifyJournalCompleted(String key) {
      delegate.notifyJournalCompleted(key);
    }

    @Override
    public void notifyJournalDeleted(String key) {
      delegate.notifyJournalDeleted(key);
    }

    @Override
    public void notifyMailboxChanged(String key) {
      delegate.notifyMailboxChanged(key);
    }

    @Override
    public void notifyMailboxDeleted(String key) {
      delegate.notifyMailboxDeleted(key);
    }

    @Override
    public NotifierSubscription subscribeToAtom(String key, Consumer<Notification> handler) {
      return delegate.subscribeToAtom(key, handler);
    }

    @Override
    public NotifierSubscription subscribeToMailbox(String key, Consumer<Notification> handler) {
      return delegate.subscribeToMailbox(key, handler);
    }
  }
}
