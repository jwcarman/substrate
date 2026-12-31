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
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.Subscriber;
import org.jwcarman.substrate.Subscription;
import org.jwcarman.substrate.core.lifecycle.ShutdownCoordinator;

class CallbackPumpSubscriptionTest {

  private static final Duration AWAIT_TIMEOUT = Duration.ofSeconds(5);

  private Subscription startPump(Handoff<String> handoff, Subscriber<String> subscriber) {
    var source = new DefaultBlockingSubscription<>(handoff, () -> {}, new ShutdownCoordinator());
    return new CallbackPumpSubscription<>(source, subscriber);
  }

  @Test
  void onNextIsInvokedForEachValue() {
    var handoff = new SingleSlotHandoff<String>();
    var received = new CopyOnWriteArrayList<String>();
    var latch = new CountDownLatch(2);

    startPump(
        handoff,
        value -> {
          received.add(value);
          latch.countDown();
        });

    handoff.deliver("first");
    await().atMost(AWAIT_TIMEOUT).until(() -> received.size() >= 1);
    handoff.deliver("second");

    await().atMost(AWAIT_TIMEOUT).until(() -> received.size() >= 2);
    assertThat(received).contains("first", "second");
  }

  @Test
  void onNextExceptionDoesNotStopDelivery() {
    var handoff = new BoundedQueueHandoff<String>(10);
    var received = new CopyOnWriteArrayList<String>();

    startPump(
        handoff,
        value -> {
          received.add(value);
          if (value.equals("throw")) {
            throw new RuntimeException("handler error");
          }
        });

    handoff.deliver("throw");
    handoff.deliver("after-throw");

    await().atMost(AWAIT_TIMEOUT).until(() -> received.size() >= 2);
    assertThat(received).containsExactly("throw", "after-throw");
  }

  @Test
  void onCompleteFiresOnCompletion() {
    var handoff = new SingleSlotHandoff<String>();
    var completedRef = new CountDownLatch(1);

    var sub =
        startPump(
            handoff,
            new DefaultSubscriberBuilder<String>()
                .onNext(v -> {})
                .onCompleted(completedRef::countDown)
                .build());

    handoff.markCompleted();

    await().atMost(AWAIT_TIMEOUT).until(() -> completedRef.getCount() == 0);
    await().atMost(AWAIT_TIMEOUT).until(() -> !sub.isActive());
  }

  @Test
  void onExpirationFiresOnExpired() {
    var handoff = new SingleSlotHandoff<String>();
    var expiredLatch = new CountDownLatch(1);

    var sub =
        startPump(
            handoff,
            new DefaultSubscriberBuilder<String>()
                .onNext(v -> {})
                .onExpired(expiredLatch::countDown)
                .build());

    handoff.markExpired();

    await().atMost(AWAIT_TIMEOUT).until(() -> expiredLatch.getCount() == 0);
    await().atMost(AWAIT_TIMEOUT).until(() -> !sub.isActive());
  }

  @Test
  void onDeleteFiresOnDeleted() {
    var handoff = new SingleSlotHandoff<String>();
    var deletedLatch = new CountDownLatch(1);

    var sub =
        startPump(
            handoff,
            new DefaultSubscriberBuilder<String>()
                .onNext(v -> {})
                .onDeleted(deletedLatch::countDown)
                .build());

    handoff.markDeleted();

    await().atMost(AWAIT_TIMEOUT).until(() -> deletedLatch.getCount() == 0);
    await().atMost(AWAIT_TIMEOUT).until(() -> !sub.isActive());
  }

  @Test
  void onErrorFiresOnErrored() {
    var handoff = new SingleSlotHandoff<String>();
    var errorRef = new AtomicReference<Throwable>();
    var errorLatch = new CountDownLatch(1);

    var sub =
        startPump(
            handoff,
            new DefaultSubscriberBuilder<String>()
                .onNext(v -> {})
                .onError(cause -> {
                  errorRef.set(cause);
                  errorLatch.countDown();
                })
                .build());

    var boom = new RuntimeException("boom");
    handoff.error(boom);

    await().atMost(AWAIT_TIMEOUT).until(() -> errorLatch.getCount() == 0);
    assertThat(errorRef.get()).isSameAs(boom);
    await().atMost(AWAIT_TIMEOUT).until(() -> !sub.isActive());
  }

  @Test
  void onCancelledFiresOnCancelled() {
    var handoff = new SingleSlotHandoff<String>();
    var cancelledLatch = new CountDownLatch(1);

    var sub =
        startPump(
            handoff,
            new DefaultSubscriberBuilder<String>()
                .onNext(v -> {})
                .onCancelled(cancelledLatch::countDown)
                .build());

    handoff.markCancelled();

    await().atMost(AWAIT_TIMEOUT).until(() -> cancelledLatch.getCount() == 0);
    await().atMost(AWAIT_TIMEOUT).until(() -> !sub.isActive());
  }

  @Test
  void defaultSubscriberHandlersAreNoOps() {
    var handoff = new SingleSlotHandoff<String>();
    var sub = startPump(handoff, value -> {});

    handoff.markCompleted();

    await().atMost(AWAIT_TIMEOUT).until(() -> !sub.isActive());
  }

  @Test
  void cancelStopsHandlerLoop() {
    var handoff = new SingleSlotHandoff<String>();
    var sub = startPump(handoff, value -> {});

    assertThat(sub.isActive()).isTrue();
    sub.cancel();

    await().atMost(Duration.ofMillis(500)).until(() -> !sub.isActive());
  }

  @Test
  void cancelOnIdleSubscriptionExitsQuickly() {
    var handoff = new SingleSlotHandoff<String>();
    var sub = startPump(handoff, value -> {});

    await().atMost(Duration.ofMillis(200)).until(sub::isActive);

    long start = System.nanoTime();
    sub.cancel();
    await().atMost(Duration.ofMillis(200)).until(() -> !sub.isActive());
    long elapsed = System.nanoTime() - start;

    assertThat(Duration.ofNanos(elapsed)).isLessThan(Duration.ofMillis(200));
  }

  @Test
  void idleSubscriptionDoesNoPeriodicWork() {
    var handoff = new SingleSlotHandoff<String>();
    var pullCount = new AtomicInteger(0);

    var countingHandoff =
        new Handoff<String>() {
          @Override
          public void deliver(String item) {
            handoff.deliver(item);
          }

          @Override
          public org.jwcarman.substrate.NextResult<String> poll(Duration timeout) {
            pullCount.incrementAndGet();
            return handoff.poll(timeout);
          }

          @Override
          public void error(Throwable cause) {
            handoff.error(cause);
          }

          @Override
          public void markCompleted() {
            handoff.markCompleted();
          }

          @Override
          public void markExpired() {
            handoff.markExpired();
          }

          @Override
          public void markDeleted() {
            handoff.markDeleted();
          }

          @Override
          public void markCancelled() {
            handoff.markCancelled();
          }
        };

    var sub = startPump(countingHandoff, value -> {});

    await().atMost(Duration.ofMillis(200)).until(sub::isActive);

    int pullsBefore = pullCount.get();
    await()
        .during(Duration.ofSeconds(3))
        .atMost(Duration.ofSeconds(4))
        .until(() -> (pullCount.get() - pullsBefore) <= 1);

    sub.cancel();
    await().atMost(Duration.ofMillis(500)).until(() -> !sub.isActive());
  }

  @Test
  void externalInterruptExitsHandlerLoop() throws Exception {
    var handoff = new SingleSlotHandoff<String>();
    var threadRef = new AtomicReference<Thread>();
    var started = new CountDownLatch(1);
    var received = new CopyOnWriteArrayList<String>();

    var capturingHandoff =
        new Handoff<String>() {
          @Override
          public void deliver(String item) {
            handoff.deliver(item);
          }

          @Override
          public org.jwcarman.substrate.NextResult<String> poll(Duration timeout) {
            threadRef.compareAndSet(null, Thread.currentThread());
            started.countDown();
            return handoff.poll(timeout);
          }

          @Override
          public void error(Throwable cause) {
            handoff.error(cause);
          }

          @Override
          public void markCompleted() {
            handoff.markCompleted();
          }

          @Override
          public void markExpired() {
            handoff.markExpired();
          }

          @Override
          public void markDeleted() {
            handoff.markDeleted();
          }

          @Override
          public void markCancelled() {
            handoff.markCancelled();
          }
        };

    var sub = startPump(capturingHandoff, received::add);

    assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();

    threadRef.get().interrupt();

    await().atMost(Duration.ofMillis(500)).until(() -> !sub.isActive());

    handoff.deliver("after-interrupt");
    await()
        .during(Duration.ofMillis(100))
        .atMost(Duration.ofMillis(500))
        .until(() -> !received.contains("after-interrupt"));
  }

  @Test
  void interruptDoesNotFireOnError() throws Exception {
    var handoff = new SingleSlotHandoff<String>();
    var threadRef = new AtomicReference<Thread>();
    var started = new CountDownLatch(1);
    var errorFired = new AtomicBoolean(false);

    var capturingHandoff =
        new Handoff<String>() {
          @Override
          public void deliver(String item) {
            handoff.deliver(item);
          }

          @Override
          public org.jwcarman.substrate.NextResult<String> poll(Duration timeout) {
            threadRef.compareAndSet(null, Thread.currentThread());
            started.countDown();
            return handoff.poll(timeout);
          }

          @Override
          public void error(Throwable cause) {
            handoff.error(cause);
          }

          @Override
          public void markCompleted() {
            handoff.markCompleted();
          }

          @Override
          public void markExpired() {
            handoff.markExpired();
          }

          @Override
          public void markDeleted() {
            handoff.markDeleted();
          }

          @Override
          public void markCancelled() {
            handoff.markCancelled();
          }
        };

    startPump(
        capturingHandoff,
        new DefaultSubscriberBuilder<String>()
            .onNext(v -> {})
            .onError(cause -> errorFired.set(true))
            .build());

    assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
    threadRef.get().interrupt();

    await()
        .during(Duration.ofMillis(200))
        .atMost(Duration.ofMillis(500))
        .until(() -> !errorFired.get());
  }

  @Test
  void onCompleteHandlerExceptionIsSwallowed() {
    var handoff = new SingleSlotHandoff<String>();

    var sub =
        startPump(
            handoff,
            new DefaultSubscriberBuilder<String>()
                .onNext(v -> {})
                .onCompleted(() -> {
                  throw new RuntimeException("onComplete blew up");
                })
                .build());

    handoff.markCompleted();

    await().atMost(AWAIT_TIMEOUT).until(() -> !sub.isActive());
  }

  @Test
  void onExpirationHandlerExceptionIsSwallowed() {
    var handoff = new SingleSlotHandoff<String>();

    var sub =
        startPump(
            handoff,
            new DefaultSubscriberBuilder<String>()
                .onNext(v -> {})
                .onExpired(() -> {
                  throw new RuntimeException("onExpiration blew up");
                })
                .build());

    handoff.markExpired();

    await().atMost(AWAIT_TIMEOUT).until(() -> !sub.isActive());
  }

  @Test
  void onDeleteHandlerExceptionIsSwallowed() {
    var handoff = new SingleSlotHandoff<String>();

    var sub =
        startPump(
            handoff,
            new DefaultSubscriberBuilder<String>()
                .onNext(v -> {})
                .onDeleted(() -> {
                  throw new RuntimeException("onDelete blew up");
                })
                .build());

    handoff.markDeleted();

    await().atMost(AWAIT_TIMEOUT).until(() -> !sub.isActive());
  }

  @Test
  void onErrorHandlerExceptionIsSwallowed() {
    var handoff = new SingleSlotHandoff<String>();

    var sub =
        startPump(
            handoff,
            new DefaultSubscriberBuilder<String>()
                .onNext(v -> {})
                .onError(cause -> {
                  throw new RuntimeException("onError blew up");
                })
                .build());

    handoff.error(new RuntimeException("original"));

    await().atMost(AWAIT_TIMEOUT).until(() -> !sub.isActive());
  }

  @Test
  void onCancelledHandlerExceptionIsSwallowed() {
    var handoff = new SingleSlotHandoff<String>();

    var sub =
        startPump(
            handoff,
            new DefaultSubscriberBuilder<String>()
                .onNext(v -> {})
                .onCancelled(() -> {
                  throw new RuntimeException("onCancelled blew up");
                })
                .build());

    handoff.markCancelled();

    await().atMost(AWAIT_TIMEOUT).until(() -> !sub.isActive());
  }

  @Test
  void valuePushedWhileParkedWakesHandlerImmediately() {
    var handoff = new SingleSlotHandoff<String>();
    var received = new CopyOnWriteArrayList<String>();

    startPump(handoff, received::add);

    await().atMost(Duration.ofMillis(200)).pollInterval(Duration.ofMillis(10)).until(() -> true);

    handoff.deliver("wake-up");

    await()
        .atMost(Duration.ofMillis(200))
        .pollInterval(Duration.ofMillis(10))
        .until(() -> received.contains("wake-up"));
  }

  @Test
  void wrappingAnAlreadyCancelledSourceStillDeliversOnCancelled() {
    var handoff = new SingleSlotHandoff<String>();
    var coordinator = new ShutdownCoordinator();
    var source = new DefaultBlockingSubscription<>(handoff, () -> {}, coordinator);

    // Cancel the source BEFORE wrapping it in the pump — the pump's first
    // call to next() should observe the handoff's Cancelled marker and
    // dispatch onCancelled to the subscriber.
    source.cancel();

    var cancelledCount = new AtomicInteger(0);
    var latch = new CountDownLatch(1);

    var sub =
        new CallbackPumpSubscription<>(
            source,
            new DefaultSubscriberBuilder<String>()
                .onNext(v -> {})
                .onCancelled(() -> {
                  cancelledCount.incrementAndGet();
                  latch.countDown();
                })
                .build());

    await().atMost(Duration.ofSeconds(1)).until(() -> latch.getCount() == 0);
    await().atMost(Duration.ofMillis(500)).until(() -> !sub.isActive());
    assertThat(cancelledCount.get()).isEqualTo(1);
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class When_cancelled {

    private final BoundedQueueHandoff<String> handoff = new BoundedQueueHandoff<>(10);
    private final List<String> events = new CopyOnWriteArrayList<>();
    private final CountDownLatch cancelled = new CountDownLatch(1);

    private Subscription startPumpRecording(Consumer<String> onNext) {
      return startPump(
          handoff,
          new DefaultSubscriberBuilder<String>()
              .onNext(value -> {
                events.add(value);
                onNext.accept(value);
              })
              .onCompleted(() -> events.add("completed"))
              .onCancelled(() -> {
                events.add(
                    Thread.currentThread().isInterrupted()
                        ? "cancelled, interrupted"
                        : "cancelled");
                cancelled.countDown();
              })
              .build());
    }

    @Test
    void lets_a_running_callback_finish_uninterrupted_and_then_reports_it() throws Exception {
      var inCallback = new CountDownLatch(1);
      var release = new CountDownLatch(1);
      Subscription sub =
          startPumpRecording(value -> {
            inCallback.countDown();
            try {
              release.await();
              events.add("finished");
            } catch (InterruptedException _) {
              events.add("interrupted");
            }
          });
      handoff.deliver("value");
      assertThat(inCallback.await(5, TimeUnit.SECONDS)).isTrue();

      sub.cancel();
      release.countDown();

      assertThat(cancelled.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(events).containsExactly("value", "finished", "cancelled");
    }

    @Test
    void from_inside_a_callback_skips_what_is_queued_and_reports_it() throws Exception {
      var self = new CompletableFuture<Subscription>();
      handoff.deliver("first");
      handoff.deliver("second");
      handoff.markCompleted();
      self.complete(startPumpRecording(value -> self.join().cancel()));

      assertThat(cancelled.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(events).containsExactly("first", "cancelled");
    }

    @Test
    void while_idle_reports_it_without_the_interrupt_flag() throws Exception {
      Subscription sub = startPumpRecording(value -> {});

      sub.cancel();

      assertThat(cancelled.await(5, TimeUnit.SECONDS)).isTrue();
      assertThat(events).containsExactly("cancelled");
    }
  }
}
