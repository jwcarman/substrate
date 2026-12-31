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
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jwcarman.substrate.BlockingSubscription;
import org.jwcarman.substrate.NextResult;
import org.jwcarman.substrate.Subscriber;
import org.jwcarman.substrate.Subscription;

/**
 * A thin push-style wrapper around a {@link BlockingSubscription} that dispatches each {@link
 * NextResult} to a {@link Subscriber} on a dedicated virtual thread.
 *
 * <p>All lifecycle state (the {@code done} flag, the feeder canceller, shutdown-coordinator
 * registration, the handoff wakeup) lives in the wrapped {@code BlockingSubscription}. This class
 * only adds the pump thread and the dispatch switch.
 *
 * <p>The pump loop is intentionally a {@code static} method that takes {@code source} and {@code
 * subscriber} as parameters rather than reading them from instance fields. The lambda used to start
 * the virtual thread therefore captures two locals — not {@code this} — so the pump thread never
 * touches a half-constructed outer object. No {@code this}-escape from the constructor.
 *
 * @param <T> the type of values delivered to the subscriber
 */
public final class CallbackPumpSubscription<T> implements Subscription {

  private static final Log log = LogFactory.getLog(CallbackPumpSubscription.class);
  private static final Duration MAX_POLL_DURATION = Duration.ofDays(365);

  private final BlockingSubscription<T> source;

  /**
   * Starts pumping values from a blocking subscription into a callback subscriber.
   *
   * @param source the subscription to drain
   * @param subscriber the handlers to invoke for each value and terminal signal
   */
  public CallbackPumpSubscription(BlockingSubscription<T> source, Subscriber<T> subscriber) {
    this.source = source;
    // Capture source + subscriber as LOCALS — the lambda never touches `this`.
    Thread.ofVirtual()
        .name("substrate-callback-handler", 0)
        .start(() -> pumpLoop(source, subscriber));
  }

  @Override
  public boolean isActive() {
    return source.isActive();
  }

  @Override
  public void cancel() {
    // Cancelling the source marks its handoff, which wakes a pump parked in next(). A pump that is
    // busy in a user callback is left to finish it: interrupting would break whatever the callback
    // is doing, such as a JDBC call, whose driver closes the connection when interrupted.
    source.cancel();
  }

  /**
   * Runs the pump loop. Always performs at least one pull so that a source which was already
   * cancelled or terminated before the pump thread started still has its terminal marker dispatched
   * to the subscriber. Testing liveness at the top of the loop would skip that marker and the
   * subscriber would never see the terminal event.
   *
   * <p>A source cancelled while a callback runs is inactive before its terminal marker has been
   * pulled. Pulling it now could first yield values queued before the cancellation, or a marker set
   * earlier, so the cancellation is reported directly.
   */
  private static <T> void pumpLoop(BlockingSubscription<T> source, Subscriber<T> subscriber) {
    NextResult<T> result;
    do {
      result = source.next(MAX_POLL_DURATION);
      dispatch(result, subscriber);
      if (Thread.currentThread().isInterrupted()) {
        return;
      }
    } while (source.isActive());
    if (!result.isTerminal()) {
      safeRun(subscriber::onCancelled, "onCancelled");
    }
  }

  private static <T> void dispatch(NextResult<T> result, Subscriber<T> subscriber) {
    switch (result) {
      case NextResult.Value<T>(T value) -> safeOnNext(subscriber, value);
      case NextResult.Timeout<T> _ -> {
        /* re-check loop condition */
      }
      case NextResult.Completed<T> _ -> safeRun(subscriber::onCompleted, "onCompleted");
      case NextResult.Expired<T> _ -> safeRun(subscriber::onExpired, "onExpired");
      case NextResult.Deleted<T> _ -> safeRun(subscriber::onDeleted, "onDeleted");
      case NextResult.Cancelled<T> _ -> safeRun(subscriber::onCancelled, "onCancelled");
      case NextResult.Errored<T>(Throwable cause) ->
          safeRun(() -> subscriber.onError(cause), "onError");
    }
  }

  private static <T> void safeOnNext(Subscriber<T> subscriber, T value) {
    try {
      subscriber.onNext(value);
    } catch (RuntimeException e) {
      log.warn("onNext handler threw", e);
    }
  }

  private static void safeRun(Runnable action, String label) {
    try {
      action.run();
    } catch (RuntimeException e) {
      log.warn(label + " handler threw", e);
    }
  }
}
