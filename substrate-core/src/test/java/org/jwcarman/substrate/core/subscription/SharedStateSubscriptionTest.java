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

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.IntStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.jwcarman.codec.Codec;
import org.jwcarman.codec.jackson.JacksonCodecFactory;
import org.jwcarman.substrate.BlockingSubscription;
import org.jwcarman.substrate.NextResult;
import org.jwcarman.substrate.atom.Snapshot;
import org.jwcarman.substrate.core.atom.AtomContext;
import org.jwcarman.substrate.core.atom.DefaultAtom;
import org.jwcarman.substrate.core.atom.RawAtom;
import org.jwcarman.substrate.core.lifecycle.ShutdownCoordinator;
import org.jwcarman.substrate.core.mailbox.DefaultMailbox;
import org.jwcarman.substrate.core.mailbox.MailboxContext;
import org.jwcarman.substrate.core.memory.atom.InMemoryAtomSpi;
import org.jwcarman.substrate.core.memory.mailbox.InMemoryMailboxSpi;
import org.jwcarman.substrate.core.memory.notifier.InMemoryNotifier;
import org.jwcarman.substrate.core.notifier.DefaultNotifier;
import org.jwcarman.substrate.core.notifier.Notifier;
import org.jwcarman.substrate.core.notifier.NotifierSubscription;
import org.jwcarman.substrate.core.transform.PayloadTransformer;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.json.JsonMapper;

@DisplayNameGeneration(ReplaceUnderscores.class)
@ExtendWith(OutputCaptureExtension.class)
class SharedStateSubscriptionTest {

  private static final String KEY = "substrate:test:shared";
  private static final Duration TTL = Duration.ofMinutes(5);
  private static final Duration POLL = Duration.ofMillis(100);
  private static final Duration SOON = Duration.ofSeconds(10);
  private static final Duration LONG = Duration.ofHours(1);

  private final AtomicInteger reads = new AtomicInteger();
  private final Set<Thread> readingThreads = ConcurrentHashMap.newKeySet();
  private final ShutdownCoordinator coordinator = new ShutdownCoordinator();
  private final AtomicInteger listening = new AtomicInteger();
  private final Notifier notifier =
      counting(
          new DefaultNotifier(
              new InMemoryNotifier(), new JacksonCodecFactory(JsonMapper.builder().build())));

  private volatile RuntimeException failure;
  private volatile CountDownLatch held;

  /** Counts the subscriptions to the notifier that haven't been cancelled. */
  private Notifier counting(Notifier real) {
    return (Notifier)
        Proxy.newProxyInstance(
            getClass().getClassLoader(),
            new Class<?>[] {Notifier.class},
            (_, method, arguments) -> {
              Object result = method.invoke(real, arguments);
              if (!(result instanceof NotifierSubscription subscription)) {
                return result;
              }
              listening.incrementAndGet();
              return (NotifierSubscription)
                  () -> {
                    subscription.cancel();
                    listening.decrementAndGet();
                  };
            });
  }

  private void awaitRelease(StateReaders<?> readers) {
    await().atMost(SOON).until(() -> readers.size() == 0 && listening.get() == 0);
  }

  private void onRead() {
    reads.incrementAndGet();
    readingThreads.add(Thread.currentThread());
    if (failure != null) {
      throw failure;
    }
    if (held != null) {
      awaitLatch(held);
    }
  }

  private static Codec<String> codec(Function<String, String> onDecode) {
    return new Codec<>() {
      @Override
      public byte[] encode(String value) {
        return value.getBytes(UTF_8);
      }

      @Override
      public String decode(byte[] bytes) {
        return onDecode.apply(new String(bytes, UTF_8));
      }
    };
  }

  private static final Codec<String> STRINGS = codec(Function.identity());

  private static final Codec<String> FAILING =
      codec(value -> {
        throw new IllegalArgumentException(value);
      });

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Atoms {

    private final InMemoryAtomSpi spi =
        new InMemoryAtomSpi() {
          @Override
          public Optional<RawAtom> read(String key) {
            onRead();
            return super.read(key);
          }
        };

    private PayloadTransformer transformer = PayloadTransformer.IDENTITY;
    private StateReaders<RawAtom> readers;

    @BeforeEach
    void create_the_atom() {
      readers = AtomContext.readers(spi, notifier, POLL, LONG);
      spi.create(KEY, "one".getBytes(UTF_8), "token", TTL);
    }

    private DefaultAtom<String> atom(Codec<String> codec) {
      var context = new AtomContext(spi, transformer, notifier, TTL, readers, coordinator);
      return new DefaultAtom<>(context, KEY, codec, false);
    }

    @Test
    void idle_subscribers_share_one_reading_thread() {
      var atom = atom(STRINGS);
      var subscriptions = IntStream.range(0, 200).mapToObj(_ -> atom.subscribe()).toList();
      subscriptions.forEach(subscription -> assertGets(subscription, "one"));
      pause(POLL);

      int before = reads.get();
      pause(POLL.multipliedBy(5));

      assertThat(reads.get() - before).isBetween(1, 7);
      assertThat(readingThreads).hasSize(1);
    }

    @Test
    void a_failing_codec_ends_only_its_own_subscription() {
      var failing = atom(FAILING).subscribe();
      var working = atom(STRINGS).subscribe();

      assertThat(failing.next(SOON)).isInstanceOf(NextResult.Errored.class);
      assertThat(failing.isActive()).isFalse();
      assertGets(working, "one");
      atom(STRINGS).set("two", TTL);
      assertGets(working, "two");

      working.cancel();
      assertThat(readers.size()).isZero();
    }

    @Test
    void a_failed_decoding_is_logged_without_content(CapturedOutput output) {
      atom(STRINGS).set("a secret", TTL);

      var subscription = atom(FAILING).subscribe();

      assertThat(subscription.next(SOON))
          .isInstanceOfSatisfying(
              NextResult.Errored.class,
              errored -> assertThat(errored.cause()).hasMessage("a secret"));
      assertThat(output)
          .contains("atom '" + KEY + "'", "IllegalArgumentException")
          .doesNotContain("a secret");
    }

    @Test
    void a_transformer_that_decrypts_in_place_harms_nobody() {
      transformer =
          new PayloadTransformer() {
            @Override
            public byte[] encode(byte[] plaintext) {
              return flip(plaintext);
            }

            @Override
            public byte[] decode(byte[] ciphertext) {
              return flip(ciphertext);
            }

            private byte[] flip(byte[] bytes) {
              for (int i = 0; i < bytes.length; i++) {
                bytes[i] ^= 0x2A;
              }
              return bytes;
            }
          };
      var atom = atom(STRINGS);
      atom.set("secret", TTL);

      var subscriptions = IntStream.range(0, 20).mapToObj(_ -> atom.subscribe()).toList();

      subscriptions.forEach(subscription -> assertGets(subscription, "secret"));
    }

    @Test
    void callbacks_decode_on_their_own_thread() {
      var slowDecoding = new CountDownLatch(1);
      var slow =
          atom(
              codec(value -> {
                awaitLatch(slowDecoding);
                return value;
              }));
      slow.subscribe(_ -> {});
      var got = new CompletableFuture<String>();

      atom(STRINGS).subscribe(snapshot -> got.complete(snapshot.value()));

      assertThat(got).succeedsWithin(SOON).isEqualTo("one");
      slowDecoding.countDown();
    }

    @Test
    void cancel_does_not_wait_for_a_read() {
      held = new CountDownLatch(1);
      var subscription = atom(STRINGS).subscribe();
      await().atMost(SOON).until(() -> reads.get() > 0);
      var result = CompletableFuture.supplyAsync(() -> subscription.next(LONG));

      subscription.cancel();

      assertThat(result).succeedsWithin(SOON).isInstanceOf(NextResult.Cancelled.class);
      assertThat(readers.size()).isZero();
      held.countDown();
    }

    @Test
    void a_short_outage_is_a_timeout() {
      failure = new IllegalStateException("down");
      var subscription = atom(STRINGS).subscribe();

      assertThat(subscription.next(POLL.multipliedBy(5))).isInstanceOf(NextResult.Timeout.class);

      failure = null;
      assertGets(subscription, "one");
    }

    private void assertGets(BlockingSubscription<Snapshot<String>> subscription, String value) {
      assertThat(subscription.next(SOON))
          .isInstanceOfSatisfying(
              NextResult.Value.class,
              result ->
                  assertThat(result.value())
                      .isInstanceOfSatisfying(
                          Snapshot.class,
                          snapshot -> assertThat(snapshot.value()).isEqualTo(value)));
    }

    @Nested
    @DisplayNameGeneration(ReplaceUnderscores.class)
    class Every_way_of_leaving_ends_the_reader {

      @Test
      void cancel() {
        expectReleaseAfter(BlockingSubscription::cancel);
      }

      @Test
      void close() {
        expectReleaseAfter(BlockingSubscription::close);
      }

      @Test
      void expiry() {
        expectReleaseAfter(_ -> spi.delete(KEY));
      }

      @Test
      void deletion() {
        expectReleaseAfter(_ -> atom(STRINGS).delete());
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

      private void expectReleaseAfter(Consumer<BlockingSubscription<Snapshot<String>>> end) {
        var subscription = atom(STRINGS).subscribe();
        assertThat(readers.size()).isEqualTo(1);

        end.accept(subscription);

        awaitRelease(readers);
      }
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Mailboxes {

    private final InMemoryMailboxSpi spi =
        new InMemoryMailboxSpi() {
          @Override
          public Optional<byte[]> get(String key) {
            onRead();
            return super.get(key);
          }
        };

    private final StateReaders<byte[]> readers = MailboxContext.readers(spi, notifier, POLL, LONG);

    private final DefaultMailbox<String> mailbox =
        new DefaultMailbox<>(
            new MailboxContext(spi, PayloadTransformer.IDENTITY, notifier, readers, coordinator),
            KEY,
            STRINGS,
            false);

    @BeforeEach
    void create_the_mailbox() {
      spi.create(KEY, TTL);
    }

    @Test
    void idle_subscribers_share_one_reading_thread() {
      IntStream.range(0, 200).forEach(_ -> mailbox.subscribe());
      pause(POLL.multipliedBy(2));

      int before = reads.get();
      pause(POLL.multipliedBy(5));

      assertThat(reads.get() - before).isBetween(1, 7);
      assertThat(readingThreads).hasSize(1);
    }

    @Test
    void every_subscriber_gets_the_value_and_then_the_end() {
      var subscriptions = IntStream.range(0, 20).mapToObj(_ -> mailbox.subscribe()).toList();

      mailbox.deliver("value");

      subscriptions.forEach(subscription -> {
        assertThat(subscription.next(SOON)).isEqualTo(new NextResult.Value<>("value"));
        assertThat(subscription.next(SOON)).isInstanceOf(NextResult.Completed.class);
      });
      awaitRelease(readers);
    }

    @Test
    void a_failed_decoding_is_logged_without_content(CapturedOutput output) {
      var context =
          new MailboxContext(spi, PayloadTransformer.IDENTITY, notifier, readers, coordinator);
      var subscription = new DefaultMailbox<>(context, KEY, FAILING, false).subscribe();

      mailbox.deliver("a secret");

      assertThat(subscription.next(SOON))
          .isInstanceOfSatisfying(
              NextResult.Errored.class,
              errored -> assertThat(errored.cause()).hasMessage("a secret"));
      assertThat(output)
          .contains("mailbox '" + KEY + "'", "IllegalArgumentException")
          .doesNotContain("a secret");
    }

    @Test
    void one_that_is_created_again_starts_afresh() {
      var old = mailbox.subscribe();
      mailbox.deliver("old");
      await().atMost(SOON).until(() -> readers.size() == 0);
      mailbox.delete();
      spi.create(KEY, TTL);

      var fresh = mailbox.subscribe();

      assertThat(fresh.next(POLL.multipliedBy(3))).isInstanceOf(NextResult.Timeout.class);
      mailbox.deliver("new");
      assertThat(fresh.next(SOON)).isEqualTo(new NextResult.Value<>("new"));
      assertThat(old.next(SOON)).isEqualTo(new NextResult.Value<>("old"));
    }

    @Test
    void a_short_outage_is_a_timeout() {
      failure = new IllegalStateException("down");
      var subscription = mailbox.subscribe();
      assertThat(subscription.next(POLL.multipliedBy(5))).isInstanceOf(NextResult.Timeout.class);

      failure = null;
      mailbox.deliver("value");

      assertThat(subscription.next(SOON)).isEqualTo(new NextResult.Value<>("value"));
    }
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
