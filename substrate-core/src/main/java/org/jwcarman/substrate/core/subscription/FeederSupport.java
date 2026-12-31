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

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jwcarman.substrate.core.notifier.Notification;
import org.jwcarman.substrate.core.notifier.NotifierSubscription;

/**
 * Shared scaffolding for feeder threads across the three primitives ({@code Atom}, {@code Journal},
 * {@code Mailbox}). Encapsulates the notifier subscription, semaphore-based wake-up mechanism,
 * thread lifecycle, and exception handling that are identical across all three feeders.
 * Primitive-specific work is supplied via a {@link FeederStep} lambda.
 *
 * <p>Each primitive's {@code Default*.startFeeder} method calls {@link #start} to spawn a feeder
 * virtual thread and returns the canceller closure as the subscription's cleanup hook.
 */
public final class FeederSupport {

  private static final Log log = LogFactory.getLog(FeederSupport.class);

  /** How much later than the data's removal a deletion notice may come and still be told apart. */
  private static final Duration DELETION_NOTICE_WAIT = Duration.ofMillis(250);

  /** How long an idle feeder waits before it reads again, unless configured otherwise. */
  public static final Duration DEFAULT_POLL_INTERVAL = Duration.ofSeconds(1);

  private FeederSupport() {}

  /**
   * Validates a poll interval. Zero or less would have every idle feeder read in a tight loop.
   *
   * @param pollInterval the interval to check
   * @return the same interval
   * @throws IllegalArgumentException if {@code pollInterval} is zero or negative
   */
  public static Duration requirePositive(Duration pollInterval) {
    if (!pollInterval.isPositive()) {
      throw new IllegalArgumentException("pollInterval must be positive: " + pollInterval);
    }
    return pollInterval;
  }

  /**
   * Start a feeder virtual thread that drives {@code step} in a loop until the step returns
   * something other than {@link StepResult#CONTINUE}, the thread is interrupted, or a terminal
   * condition fires.
   *
   * <p>The feeder subscribes to typed notifications via the provided {@code subscribeFn}. On a
   * {@link Notification.Deleted} event, the feeder calls {@code handoff.markDeleted()} and exits.
   * When the step returns {@link StepResult#GONE}, the feeder waits up to 250 milliseconds for that
   * event, and calls {@code handoff.markExpired()} if none comes. On any uncaught {@link
   * RuntimeException} from the step, the feeder calls {@code handoff.error(cause)} and exits. The
   * notifier subscription is always cancelled in a {@code finally} block.
   *
   * @param key the backend-qualified key this feeder is associated with
   * @param subscribeFn a subscribe function already bound to the correct primitive type (e.g.
   *     {@code notifier::subscribeToAtom})
   * @param handoff the handoff that the step will push values into; also the target of {@code
   *     markDeleted} and {@code error} when those events fire
   * @param threadName the virtual thread name prefix (e.g., {@code "substrate-atom-feeder"})
   * @param pollInterval how long the feeder waits for a notification before it runs the step anyway
   * @param step the primitive-specific work to run on each iteration
   * @return a canceller closure that, when run, stops the feeder cooperatively — it clears the
   *     running flag, wakes the loop, and cancels the notifier subscription. The feeder thread is
   *     never interrupted, so a step already blocked in a backend call runs to completion before
   *     the loop exits.
   */
  public static Runnable start(
      String key,
      BiFunction<String, Consumer<Notification>, NotifierSubscription> subscribeFn,
      Handoff<?> handoff,
      String threadName,
      Duration pollInterval,
      FeederStep step) {

    requirePositive(pollInterval);
    AtomicBoolean running = new AtomicBoolean(true);
    Semaphore semaphore = new Semaphore(0);

    NotifierSubscription notifierSub =
        subscribeFn.apply(
            key,
            n -> {
              switch (n) {
                case Notification.Deleted _ -> {
                  handoff.markDeleted();
                  running.set(false);
                }
                case Notification.Changed _, Notification.Completed _ -> {
                  // wake the pump
                }
              }
              semaphore.release();
            });

    Thread.ofVirtual()
        .name(threadName, 0)
        .start(() ->
            runLoop(running, semaphore, handoff, pollInterval, step, notifierSub, threadName, key));

    return () -> {
      running.set(false);
      // Wake the loop if it is parked in waitForNudge so it observes the flag immediately. The
      // feeder thread is never interrupted: a step may be blocked in a backend call, and drivers
      // such as pgjdbc respond to an interrupt by closing the socket, which surfaces as a
      // connection error and costs the caller a pooled connection. An in-flight step is allowed to
      // finish; the loop then exits on the next turn.
      semaphore.release();
      notifierSub.cancel();
    };
  }

  private static void runLoop(
      AtomicBoolean running,
      Semaphore semaphore,
      Handoff<?> handoff,
      Duration pollInterval,
      FeederStep step,
      NotifierSubscription notifierSub,
      String threadName,
      String key) {
    String label = feederLabel(threadName, key);
    if (log.isDebugEnabled()) {
      log.debug(label + " started");
    }
    try {
      while (running.get() && !Thread.currentThread().isInterrupted()) {
        switch (step.runOnce()) {
          case CONTINUE -> waitForNudge(semaphore, pollInterval);
          case DONE -> {
            return;
          }
          case GONE -> {
            awaitDeletionNotice(running, semaphore);
            handoff.markExpired();
            return;
          }
        }
      }
    } catch (InterruptedException _) {
      Thread.currentThread().interrupt();
    } catch (RuntimeException e) {
      if (isInterrupt(e)) {
        Thread.currentThread().interrupt();
        return;
      }
      log.warn(label + " caught unexpected error", e);
      handoff.error(e);
    } finally {
      notifierSub.cancel();
      if (log.isDebugEnabled()) {
        log.debug(label + " exited");
      }
    }
  }

  private static boolean isInterrupt(Throwable t) {
    if (Thread.currentThread().isInterrupted()) {
      return true;
    }
    for (Throwable cause = t; cause != null; cause = cause.getCause()) {
      if (cause instanceof InterruptedException) {
        return true;
      }
    }
    return false;
  }

  private static String feederLabel(String threadName, String key) {
    return "Feeder '" + threadName + "' for key '" + key + "'";
  }

  private static void waitForNudge(Semaphore semaphore, Duration pollInterval)
      throws InterruptedException {
    if (semaphore.tryAcquire(TimeUnit.NANOSECONDS.convert(pollInterval), TimeUnit.NANOSECONDS)) {
      semaphore.drainPermits();
    }
  }

  /**
   * Waits until a deletion notice or a cancellation has stopped the feeder, or for {@link
   * #DELETION_NOTICE_WAIT}. A delete removes the data before it sends its notice, so a read in
   * between finds nothing, exactly as after an expiry. Whichever stopped the feeder has already
   * marked the handoff, where the first mark counts.
   */
  private static void awaitDeletionNotice(AtomicBoolean running, Semaphore semaphore)
      throws InterruptedException {
    long deadline = System.nanoTime() + DELETION_NOTICE_WAIT.toNanos();
    long left = DELETION_NOTICE_WAIT.toNanos();
    while (running.get() && semaphore.tryAcquire(left, TimeUnit.NANOSECONDS)) {
      left = deadline - System.nanoTime();
    }
  }

  /** What a feeder does after a step. */
  public enum StepResult {
    /** Run the step again, on the next notification or after the poll interval. */
    CONTINUE,

    /** Stop. The step has marked the handoff if there was anything to mark. */
    DONE,

    /**
     * Stop, because there is nothing at the key any more: it has expired or was deleted. The step
     * leaves the handoff unmarked, and the feeder finds out which it was.
     */
    GONE
  }

  /**
   * One iteration of a primitive's feeder work. Invoked repeatedly by {@link FeederSupport#start}'s
   * internal loop.
   *
   * <p>Implementations capture primitive-specific state via closure from the enclosing {@code
   * startFeeder} method. Typical state includes an atomic reference to the last-known state (token
   * or checkpoint), the handoff reference, and the codec.
   *
   * <p>Implementations may catch primitive-specific exceptions (e.g., {@code
   * JournalExpiredException}, {@code MailboxExpiredException}) inside the step body to map them to
   * {@link StepResult#GONE}. Any other uncaught {@code RuntimeException} will be caught by {@link
   * FeederSupport}'s outer catch and delivered as {@code NextResult.Errored} via {@code
   * handoff.error}.
   */
  @FunctionalInterface
  public interface FeederStep {

    /**
     * Runs one iteration of the feeder's work — typically a single SPI read and zero-or-more pushes
     * into the handoff.
     *
     * @return whether the feeder goes on
     * @throws InterruptedException if the feeder thread is interrupted while the step is blocked.
     *     Cancelling a subscription does <em>not</em> interrupt the feeder, so this fires only when
     *     something outside Substrate interrupts the thread; the feeder loop catches it and exits
     *     cleanly.
     */
    StepResult runOnce() throws InterruptedException;
  }
}
