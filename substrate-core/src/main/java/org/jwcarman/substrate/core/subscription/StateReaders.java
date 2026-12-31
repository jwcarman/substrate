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
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jwcarman.substrate.core.notifier.Notification;
import org.jwcarman.substrate.core.notifier.NotifierSubscription;

/**
 * Brings the state of keys to their subscribers on this node, with one reader for each key.
 *
 * @param <S> the type of the state, as the backend holds it
 */
public final class StateReaders<S> {

  private final SharedReaders<StateReader<S>.Member, StateReader<S>> readers =
      new SharedReaders<>();
  private final Function<String, StateReader<S>> create;
  private final Function<S, Object> version;

  /**
   * Creates a registry without any readers.
   *
   * @param kind what is read, such as {@code "atom"}, for the threads' names and the log
   * @param read reads a key; may throw, which counts as a failure of the backend
   * @param subscribe subscribes to the notifications of a key
   * @param version tells states apart: a subscriber gets a state only if its version differs from
   *     that of the last one it had
   * @param pollInterval how long an idle reader waits before it reads without having been notified
   * @param errorAfter how long reads may keep failing before subscribers end with an error; zero
   *     ends them at the first failure
   */
  public StateReaders(
      String kind,
      Function<String, Observed<S>> read,
      BiFunction<String, Consumer<Notification>, NotifierSubscription> subscribe,
      Function<S, Object> version,
      Duration pollInterval,
      Duration errorAfter) {
    this(kind, read, subscribe, version, ReaderTimings.of(pollInterval, errorAfter));
  }

  StateReaders(
      String kind,
      Function<String, Observed<S>> read,
      BiFunction<String, Consumer<Notification>, NotifierSubscription> subscribe,
      Function<S, Object> version,
      ReaderTimings timings) {
    this.version = version;
    this.create = key -> new StateReader<>(kind, key, timings, readers, subscribe, read);
  }

  /**
   * Subscribes to the state of a key. States and the end go to the handoff, on threads that must
   * not be held up: use one that never blocks.
   *
   * @param key the backend key
   * @param lastSeen the version of the state that the subscriber already has, or {@code null}
   * @param handoff receives the states and the end
   * @return ends the subscription without waiting for a read; may be run more than once
   */
  public Runnable join(String key, Object lastSeen, Handoff<S> handoff) {
    var subscription = new StateSubscription<>(key, readers, create, version, lastSeen, handoff);
    subscription.join();
    return subscription::leave;
  }

  /**
   * Returns how many keys have a reader.
   *
   * @return the number of readers
   */
  public int size() {
    return readers.size();
  }
}
