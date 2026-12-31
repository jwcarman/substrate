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
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.codec.jackson.JacksonCodecFactory;
import org.jwcarman.substrate.NextResult;
import org.jwcarman.substrate.core.memory.notifier.InMemoryNotifier;
import org.jwcarman.substrate.core.notifier.DefaultNotifier;
import org.jwcarman.substrate.core.notifier.Notifier;
import org.jwcarman.substrate.core.subscription.FeederSupport.StepResult;
import tools.jackson.databind.json.JsonMapper;

class FeederSupportTest {

  private static final Duration SHORT_TIMEOUT = Duration.ofMillis(100);
  private static final String KEY = "test-key";

  private Notifier notifier;

  @BeforeEach
  void setUp() {
    notifier =
        new DefaultNotifier(
            new InMemoryNotifier(), new JacksonCodecFactory(JsonMapper.builder().build()));
  }

  @Test
  void stepReturningContinueContinuesLoop() {
    var handoff = new SingleSlotHandoff<String>();
    var invocations = new AtomicInteger(0);

    Runnable canceller =
        FeederSupport.start(
            KEY,
            notifier::subscribeToAtom,
            handoff,
            "test-feeder",
            ReaderTimings.DEFAULT_POLL_INTERVAL,
            () -> {
              int count = invocations.incrementAndGet();
              if (count <= 3) {
                handoff.deliver("value-" + count);
                notifier.notifyAtomChanged(KEY);
              }
              return StepResult.CONTINUE;
            });

    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(invocations.get()).isGreaterThanOrEqualTo(3));

    canceller.run();
  }

  @Test
  void stepReturningDoneExitsCleanly() {
    var handoff = new SingleSlotHandoff<String>();

    Runnable canceller =
        FeederSupport.start(
            KEY,
            notifier::subscribeToAtom,
            handoff,
            "test-feeder",
            ReaderTimings.DEFAULT_POLL_INTERVAL,
            () -> {
              handoff.deliver("only-once");
              return StepResult.DONE;
            });

    assertThat(handoff.poll(Duration.ofSeconds(2))).isEqualTo(new NextResult.Value<>("only-once"));

    assertThat(handoff.poll(SHORT_TIMEOUT)).isInstanceOf(NextResult.Timeout.class);

    canceller.run();
  }

  @Test
  void uncaughtRuntimeExceptionCallsHandoffError() {
    var handoff = new SingleSlotHandoff<String>();
    var cause = new RuntimeException("boom");

    Runnable canceller =
        FeederSupport.start(
            KEY,
            notifier::subscribeToAtom,
            handoff,
            "test-feeder",
            ReaderTimings.DEFAULT_POLL_INTERVAL,
            () -> {
              throw cause;
            });

    NextResult<String> result = handoff.poll(Duration.ofSeconds(2));
    assertThat(result).isInstanceOf(NextResult.Errored.class);
    assertThat(((NextResult.Errored<String>) result).cause()).isSameAs(cause);

    canceller.run();
  }

  @Test
  void deletedNotificationCallsMarkDeletedAndExits() {
    var handoff = new SingleSlotHandoff<String>();
    var stepEntered = new CountDownLatch(1);

    Runnable canceller =
        FeederSupport.start(
            KEY,
            notifier::subscribeToAtom,
            handoff,
            "test-feeder",
            ReaderTimings.DEFAULT_POLL_INTERVAL,
            () -> {
              stepEntered.countDown();
              return StepResult.CONTINUE;
            });

    await().atMost(Duration.ofSeconds(2)).until(() -> stepEntered.getCount() == 0);

    notifier.notifyAtomDeleted(KEY);

    NextResult<String> result = handoff.poll(Duration.ofSeconds(2));
    assertThat(result).isInstanceOf(NextResult.Deleted.class);

    canceller.run();
  }

  @Test
  void cancellerStopsFeederThread() {
    var handoff = new SingleSlotHandoff<String>();
    var invocations = new AtomicInteger(0);

    Runnable canceller =
        FeederSupport.start(
            KEY,
            notifier::subscribeToAtom,
            handoff,
            "test-feeder",
            ReaderTimings.DEFAULT_POLL_INTERVAL,
            () -> {
              invocations.incrementAndGet();
              return StepResult.CONTINUE;
            });

    await()
        .atMost(Duration.ofSeconds(2))
        .untilAsserted(() -> assertThat(invocations.get()).isPositive());

    canceller.run();

    int snapshot = invocations.get();
    await()
        .during(Duration.ofMillis(300))
        .atMost(Duration.ofSeconds(2))
        .until(() -> invocations.get() == snapshot);
  }

  @Test
  void interruptExitsLoopWithoutFiringError() {
    var handoff = new SingleSlotHandoff<String>();
    var stepEntered = new CountDownLatch(1);

    Runnable canceller =
        FeederSupport.start(
            KEY,
            notifier::subscribeToAtom,
            handoff,
            "test-feeder",
            ReaderTimings.DEFAULT_POLL_INTERVAL,
            () -> {
              stepEntered.countDown();
              return StepResult.CONTINUE;
            });

    await().atMost(Duration.ofSeconds(2)).until(() -> stepEntered.getCount() == 0);

    canceller.run();

    assertThat(handoff.poll(SHORT_TIMEOUT)).isInstanceOf(NextResult.Timeout.class);
  }

  /**
   * A feeder must be stopped cooperatively, never by interrupting it mid-step. Backend drivers that
   * are blocked in a socket read (pgjdbc, for one) cannot survive {@code Thread.interrupt()}: the
   * socket is closed under them and the pooled connection is discarded as broken.
   */
  @Test
  void cancellerDoesNotInterruptAnInFlightStep() {
    var handoff = new SingleSlotHandoff<String>();
    var stepEntered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var stepExited = new CountDownLatch(1);
    var interruptedDuringStep = new AtomicBoolean(false);

    Runnable canceller =
        FeederSupport.start(
            KEY,
            notifier::subscribeToAtom,
            handoff,
            "test-feeder",
            ReaderTimings.DEFAULT_POLL_INTERVAL,
            () -> {
              stepEntered.countDown();
              try {
                // Stands in for a blocking backend call that is in flight when cancel() lands.
                release.await(2, TimeUnit.SECONDS);
                interruptedDuringStep.set(Thread.currentThread().isInterrupted());
              } catch (InterruptedException _) {
                interruptedDuringStep.set(true);
                Thread.currentThread().interrupt();
              } finally {
                stepExited.countDown();
              }
              return StepResult.CONTINUE;
            });

    await().atMost(Duration.ofSeconds(2)).until(() -> stepEntered.getCount() == 0);

    canceller.run();
    release.countDown();

    await().atMost(Duration.ofSeconds(2)).until(() -> stepExited.getCount() == 0);
    assertThat(interruptedDuringStep)
        .as("the in-flight feeder step must not be interrupted by cancellation")
        .isFalse();
  }

  @Test
  void runtimeExceptionWrappingInterruptExitsCleanlyWithoutHandoffError() {
    var handoff = new SingleSlotHandoff<String>();
    var cause = new RuntimeException("command interrupted", new InterruptedException());

    Runnable canceller =
        FeederSupport.start(
            KEY,
            notifier::subscribeToAtom,
            handoff,
            "test-feeder",
            ReaderTimings.DEFAULT_POLL_INTERVAL,
            () -> {
              throw cause;
            });

    assertThat(handoff.poll(SHORT_TIMEOUT)).isInstanceOf(NextResult.Timeout.class);

    canceller.run();
  }

  @Test
  void notificationForDifferentKeyIsIgnored() {
    var handoff = new SingleSlotHandoff<String>();
    var stepCount = new AtomicInteger(0);

    Runnable canceller =
        FeederSupport.start(
            KEY,
            notifier::subscribeToAtom,
            handoff,
            "test-feeder",
            ReaderTimings.DEFAULT_POLL_INTERVAL,
            () -> {
              stepCount.incrementAndGet();
              return StepResult.CONTINUE;
            });

    await()
        .atMost(Duration.ofSeconds(2))
        .untilAsserted(() -> assertThat(stepCount.get()).isPositive());

    notifier.notifyAtomDeleted("other-key");

    assertThat(handoff.poll(SHORT_TIMEOUT)).isInstanceOf(NextResult.Timeout.class);

    canceller.run();
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class When_the_key_is_gone {

    private final SingleSlotHandoff<String> handoff = new SingleSlotHandoff<>();
    private final CountDownLatch gone = new CountDownLatch(1);

    private Runnable startFeeder() {
      return FeederSupport.start(
          KEY,
          notifier::subscribeToAtom,
          handoff,
          "test-feeder",
          ReaderTimings.DEFAULT_POLL_INTERVAL,
          () -> {
            gone.countDown();
            return StepResult.GONE;
          });
    }

    @Test
    void it_has_expired_if_no_deletion_notice_comes() {
      startFeeder();

      assertThat(handoff.poll(Duration.ofSeconds(2))).isInstanceOf(NextResult.Expired.class);
    }

    @Test
    void it_was_deleted_if_the_notice_comes_shortly_after() throws Exception {
      startFeeder();
      assertThat(gone.await(2, TimeUnit.SECONDS)).isTrue();

      notifier.notifyAtomDeleted(KEY);

      assertThat(handoff.poll(Duration.ofSeconds(2))).isInstanceOf(NextResult.Deleted.class);
    }

    @Test
    void other_notifications_do_not_cut_the_wait_short() throws Exception {
      startFeeder();
      assertThat(gone.await(2, TimeUnit.SECONDS)).isTrue();

      notifier.notifyAtomChanged(KEY);

      assertThat(handoff.poll(Duration.ofMillis(50))).isInstanceOf(NextResult.Timeout.class);
      notifier.notifyAtomDeleted(KEY);
      assertThat(handoff.poll(Duration.ofSeconds(2))).isInstanceOf(NextResult.Deleted.class);
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Between_notifications {

    private final SingleSlotHandoff<String> handoff = new SingleSlotHandoff<>();
    private final AtomicInteger reads = new AtomicInteger();

    private Runnable startReadingEvery(Duration pollInterval) {
      return FeederSupport.start(
          KEY,
          notifier::subscribeToAtom,
          handoff,
          "test-feeder",
          pollInterval,
          () -> {
            reads.incrementAndGet();
            return StepResult.CONTINUE;
          });
    }

    @Test
    void waits_out_an_interval_longer_than_the_default() {
      Runnable canceller = startReadingEvery(Duration.ofHours(1));

      await()
          .during(Duration.ofMillis(2500))
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(() -> assertThat(reads).hasValue(1));

      canceller.run();
    }

    @Test
    void still_reads_at_once_when_notified() {
      Runnable canceller = startReadingEvery(Duration.ofHours(1));
      await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(reads).hasValue(1));

      notifier.notifyAtomChanged(KEY);

      await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(reads).hasValue(2));
      canceller.run();
    }

    @Test
    void accepts_an_interval_too_long_to_count_in_nanoseconds() {
      Runnable canceller = startReadingEvery(ChronoUnit.FOREVER.getDuration());
      await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(reads).hasValue(1));

      notifier.notifyAtomChanged(KEY);

      await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(reads).hasValue(2));
      canceller.run();
    }

    @Test
    void rejects_an_interval_of_zero() {
      assertThatIllegalArgumentException()
          .isThrownBy(() -> startReadingEvery(Duration.ZERO))
          .withMessage("pollInterval must be positive: PT0S");
    }
  }
}
