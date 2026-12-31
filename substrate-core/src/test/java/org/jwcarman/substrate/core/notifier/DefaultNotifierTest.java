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
package org.jwcarman.substrate.core.notifier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.lang.ref.WeakReference;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.codec.CodecFactory;
import org.jwcarman.codec.jackson.JacksonCodecFactory;
import org.jwcarman.substrate.core.memory.notifier.InMemoryNotifier;
import tools.jackson.databind.json.JsonMapper;

class DefaultNotifierTest {

  private static final CodecFactory CODEC_FACTORY =
      new JacksonCodecFactory(JsonMapper.builder().build());

  private DefaultNotifier notifier;

  @BeforeEach
  void setUp() {
    notifier = new DefaultNotifier(new InMemoryNotifier(), CODEC_FACTORY);
  }

  @Test
  void atomChangedRoutesToAtomSubscriber() {
    List<Notification> received = new ArrayList<>();
    notifier.subscribeToAtom("key1", received::add);

    notifier.notifyAtomChanged("key1");

    assertThat(received).hasSize(1);
    assertThat(received.getFirst()).isInstanceOf(Notification.Changed.class);
    assertThat(received.getFirst().key()).isEqualTo("key1");
  }

  @Test
  void atomDeletedRoutesToAtomSubscriber() {
    List<Notification> received = new ArrayList<>();
    notifier.subscribeToAtom("key1", received::add);

    notifier.notifyAtomDeleted("key1");

    assertThat(received).hasSize(1);
    assertThat(received.getFirst()).isInstanceOf(Notification.Deleted.class);
  }

  @Test
  void journalChangedRoutesToJournalSubscriber() {
    List<Notification> received = new ArrayList<>();
    notifier.subscribeToJournal("key1", received::add);

    notifier.notifyJournalChanged("key1");

    assertThat(received).hasSize(1);
    assertThat(received.getFirst()).isInstanceOf(Notification.Changed.class);
  }

  @Test
  void journalCompletedRoutesToJournalSubscriber() {
    List<Notification> received = new ArrayList<>();
    notifier.subscribeToJournal("key1", received::add);

    notifier.notifyJournalCompleted("key1");

    assertThat(received).hasSize(1);
    assertThat(received.getFirst()).isInstanceOf(Notification.Completed.class);
  }

  @Test
  void journalDeletedRoutesToJournalSubscriber() {
    List<Notification> received = new ArrayList<>();
    notifier.subscribeToJournal("key1", received::add);

    notifier.notifyJournalDeleted("key1");

    assertThat(received).hasSize(1);
    assertThat(received.getFirst()).isInstanceOf(Notification.Deleted.class);
  }

  @Test
  void mailboxChangedRoutesToMailboxSubscriber() {
    List<Notification> received = new ArrayList<>();
    notifier.subscribeToMailbox("key1", received::add);

    notifier.notifyMailboxChanged("key1");

    assertThat(received).hasSize(1);
    assertThat(received.getFirst()).isInstanceOf(Notification.Changed.class);
  }

  @Test
  void mailboxDeletedRoutesToMailboxSubscriber() {
    List<Notification> received = new ArrayList<>();
    notifier.subscribeToMailbox("key1", received::add);

    notifier.notifyMailboxDeleted("key1");

    assertThat(received).hasSize(1);
    assertThat(received.getFirst()).isInstanceOf(Notification.Deleted.class);
  }

  @Test
  void notificationForDifferentKeyNotDelivered() {
    List<Notification> received = new ArrayList<>();
    notifier.subscribeToAtom("key1", received::add);

    notifier.notifyAtomChanged("key2");

    assertThat(received).isEmpty();
  }

  @Test
  void notificationForDifferentTypeNotDelivered() {
    List<Notification> received = new ArrayList<>();
    notifier.subscribeToAtom("key1", received::add);

    notifier.notifyJournalChanged("key1");

    assertThat(received).isEmpty();
  }

  @Test
  void multipleHandlersForSameKeyAllReceive() {
    List<Notification> handler1 = new ArrayList<>();
    List<Notification> handler2 = new ArrayList<>();
    notifier.subscribeToAtom("key1", handler1::add);
    notifier.subscribeToAtom("key1", handler2::add);

    notifier.notifyAtomChanged("key1");

    assertThat(handler1).hasSize(1);
    assertThat(handler2).hasSize(1);
  }

  @Test
  void unsubscribeStopsDelivery() {
    List<Notification> received = new ArrayList<>();
    NotifierSubscription sub = notifier.subscribeToAtom("key1", received::add);

    notifier.notifyAtomChanged("key1");
    assertThat(received).hasSize(1);

    sub.cancel();

    notifier.notifyAtomChanged("key1");
    assertThat(received).hasSize(1);
  }

  @Test
  void handlerExceptionDoesNotBreakOtherHandlers() {
    List<Notification> received = new ArrayList<>();
    notifier.subscribeToAtom(
        "key1",
        n -> {
          throw new RuntimeException("boom");
        });
    notifier.subscribeToAtom("key1", received::add);

    notifier.notifyAtomChanged("key1");

    assertThat(received).hasSize(1);
  }

  @Test
  void malformedPayloadIsDropped() {
    InMemoryNotifier spi = new InMemoryNotifier();
    DefaultNotifier localNotifier = new DefaultNotifier(spi, CODEC_FACTORY);

    List<Notification> received = new ArrayList<>();
    localNotifier.subscribeToAtom("key1", received::add);

    spi.notify(new byte[] {0, 1, 2, 3});

    assertThat(received).isEmpty();
  }

  @Test
  void notificationToNonSubscribedKeyDroppedSilently() {
    AtomicReference<Notification> captured = new AtomicReference<>();
    notifier.subscribeToAtom("key1", captured::set);

    notifier.notifyAtomChanged("key-nobody-cares-about");

    assertThat(captured.get()).isNull();
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class When_subscriptions_end {

    @Test
    void forgets_a_key_once_its_last_subscription_is_cancelled() {
      WeakReference<String> key = subscribeTwiceAndCancelBoth();

      await()
          .atMost(Duration.ofSeconds(10))
          .untilAsserted(() -> {
            System.gc();
            assertThat(key.get()).isNull();
          });
    }

    /** In a method of its own, so no local variable of the test keeps the key reachable. */
    private WeakReference<String> subscribeTwiceAndCancelBoth() {
      String key = UUID.randomUUID().toString();
      NotifierSubscription first = notifier.subscribeToJournal(key, n -> {});
      NotifierSubscription second = notifier.subscribeToJournal(key, n -> {});
      first.cancel();
      second.cancel();
      return new WeakReference<>(key);
    }

    @Test
    void still_delivers_to_the_subscriptions_that_remain() {
      List<Notification> received = new ArrayList<>();
      NotifierSubscription cancelled = notifier.subscribeToJournal("key1", n -> {});
      notifier.subscribeToJournal("key1", received::add);

      cancelled.cancel();
      notifier.notifyJournalChanged("key1");

      assertThat(received).hasSize(1);
    }

    @Test
    void delivers_to_a_subscription_made_after_the_key_was_forgotten() {
      List<Notification> received = new ArrayList<>();
      NotifierSubscription cancelled = notifier.subscribeToJournal("key1", n -> {});
      cancelled.cancel();
      notifier.subscribeToJournal("key1", received::add);

      cancelled.cancel();
      notifier.notifyJournalChanged("key1");

      assertThat(received).hasSize(1);
    }

    @Test
    void never_loses_a_subscription_made_while_the_last_one_is_cancelled() throws Exception {
      try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
        for (int i = 0; i < 20_000; i++) {
          String key = "key" + i;
          AtomicInteger received = new AtomicInteger();
          NotifierSubscription last = notifier.subscribeToJournal(key, n -> {});
          CyclicBarrier together = new CyclicBarrier(2);
          Future<?> cancelling =
              executor.submit(() -> {
                together.await();
                last.cancel();
                return null;
              });

          together.await();
          notifier.subscribeToJournal(key, n -> received.incrementAndGet());
          cancelling.get();
          notifier.notifyJournalChanged(key);

          assertThat(received).as("deliveries for %s", key).hasValue(1);
        }
      }
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class In_the_callers_transaction {

    private final List<String> sent = new ArrayList<>();
    private final DefaultNotifier overRecordingTransport =
        new DefaultNotifier(
            new NotifierSpi() {
              @Override
              public void notify(byte[] payload) {
                sent.add("with the transaction");
              }

              @Override
              public void notifyAtOnce(byte[] payload) {
                sent.add("at once");
              }

              @Override
              public NotifierSubscription subscribe(Consumer<byte[]> handler) {
                return () -> {};
              }
            },
            CODEC_FACTORY);

    @Test
    void journal_notices_are_sent_at_once() {
      overRecordingTransport.notifyJournalChanged("key");
      overRecordingTransport.notifyJournalCompleted("key");
      overRecordingTransport.notifyJournalDeleted("key");

      assertThat(sent).containsExactly("at once", "at once", "at once");
    }

    @Test
    void atom_and_mailbox_notices_go_with_the_transaction() {
      overRecordingTransport.notifyAtomChanged("key");
      overRecordingTransport.notifyAtomDeleted("key");
      overRecordingTransport.notifyMailboxChanged("key");
      overRecordingTransport.notifyMailboxDeleted("key");

      assertThat(sent).hasSize(4).containsOnly("with the transaction");
    }
  }
}
