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

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * One subscription to the state of a key: its slot, what it had last, and the reader it is at.
 *
 * <p>It moves to the key's next reader when its reader ends without a word on it. Moving and
 * leaving may happen at the same time. Each notes what it does before it looks at what the other
 * has done, so at least one of them sees the other, and no reader is left with a subscriber that is
 * gone.
 *
 * @param <S> the type of the state, as the backend holds it
 */
final class StateSubscription<S> {

  private final String key;
  private final SharedReaders<StateReader<S>.Member, StateReader<S>> readers;
  private final Function<String, StateReader<S>> newReader;
  private final Function<S, Object> version;
  private final Handoff<S> handoff;
  private final long registeredAtNanos = System.nanoTime();
  private final AtomicReference<StateReader<S>.Member> place = new AtomicReference<>();

  private final AtomicReference<Object> lastVersion;
  private volatile boolean left;

  StateSubscription(
      String key,
      SharedReaders<StateReader<S>.Member, StateReader<S>> readers,
      Function<String, StateReader<S>> newReader,
      Function<S, Object> version,
      Object lastVersion,
      Handoff<S> handoff) {
    this.key = key;
    this.readers = readers;
    this.newReader = newReader;
    this.version = version;
    this.lastVersion = new AtomicReference<>(lastVersion);
    this.handoff = handoff;
  }

  Handoff<S> handoff() {
    return handoff;
  }

  long registeredAtNanos() {
    return registeredAtNanos;
  }

  void join() {
    readers.join(
        key,
        () -> newReader.apply(key),
        reader -> {
          StateReader<S>.Member member = reader.newMember(this);
          // Right here, because the reader may give this member up before join returns.
          place.set(member);
          return member;
        });
  }

  /** Joins the key's next reader. The previous one comes last, so that no deletion is missed. */
  void moveFrom(StateReader<S>.Member previous) {
    if (!left) {
      join();
    }
    previous.leave();
    if (left) {
      leavePlace();
    }
  }

  void leave() {
    left = true;
    leavePlace();
  }

  private void leavePlace() {
    place.get().leave();
  }

  /** Called by the thread of the reader that this subscription is at. */
  void offer(S state) {
    Object offered = version.apply(state);
    if (!Objects.equals(offered, lastVersion.get())) {
      lastVersion.set(offered);
      handoff.deliver(state);
    }
  }
}
