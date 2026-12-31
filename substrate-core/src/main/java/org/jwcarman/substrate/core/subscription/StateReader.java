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

import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import org.jwcarman.substrate.core.notifier.Notification;
import org.jwcarman.substrate.core.notifier.NotifierSubscription;

/**
 * Reads the newest state of one key, and puts it into the slot of each subscriber that hasn't had
 * it yet.
 *
 * @param <S> the type of the state, as the backend holds it
 */
final class StateReader<S> extends SharedReader<StateReader<S>.Member> {

  private final Function<String, Observed<S>> read;

  StateReader(
      String kind,
      String key,
      ReaderTimings timings,
      SharedReaders<StateReader<S>.Member, StateReader<S>> registry,
      BiFunction<String, Consumer<Notification>, NotifierSubscription> subscribeFn,
      Function<String, Observed<S>> read) {
    super(kind, key, timings, registry, subscribeFn);
    this.read = read;
  }

  /** A subscription's place at this reader. The subscription may outlive it. */
  final class Member extends SharedReader.Member {

    private final StateSubscription<S> subscription;

    private Member(StateSubscription<S> subscription) {
      super(StateReader.this, subscription.handoff(), subscription.registeredAtNanos());
      this.subscription = subscription;
    }

    @Override
    protected void giveUp() {
      subscription.moveFrom(this);
    }

    /** Leaves whichever reader the subscription is at: it may be moving to the next one. */
    @Override
    protected void onEnded() {
      subscription.leave();
    }
  }

  /**
   * Adds a subscription. It gets only what is read from now on: a read that has begun already may
   * return something older than what the subscriber has seen.
   */
  Member newMember(StateSubscription<S> subscription) {
    Member member = new Member(subscription);
    readNowLocked();
    return member;
  }

  @Override
  protected boolean isReadyLocked() {
    return true;
  }

  @Override
  protected boolean read(long pass) throws InterruptedException {
    return switch (read.apply(key())) {
      case Observed.Current<S>(S state) -> {
        early(pass).forEach(member -> member.subscription.offer(state));
        yield true;
      }
      case Observed.Nothing<S> _ -> true;
      case Observed.Last<S>(S state) -> {
        close();
        early(pass)
            .forEach(member -> {
              member.subscription.offer(state);
              member.end(Handoff::markCompleted);
            });
        giveUpOnLate(pass);
        yield false;
      }
      case Observed.Gone<S> _ -> {
        expire(pass);
        yield false;
      }
    };
  }
}
