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
package org.jwcarman.substrate.cassandra.journal;

import com.datastax.oss.driver.api.core.DriverException;
import com.datastax.oss.driver.api.core.servererrors.QueryValidationException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Changes journals. A change goes through only if the journal's state is still the one that it
 * follows from, so all changes of a journal have one order, whoever makes them.
 *
 * <p>With several writers, Cassandra often can't say in time whether a change went through. It may
 * even make it later. So the same change is tried again until that is certain: once the state is
 * another, it can't happen any more.
 */
final class JournalWriter {

  private static final int MOST_REMEMBERED = 10_000;
  private static final Duration BEFORE_TRYING_AGAIN = Duration.ofMillis(50);
  private static final long FIRST_PAUSE = Duration.ofMillis(5).toNanos();
  private static final int MOST_DOUBLINGS = 4;

  private final JournalTables tables;
  private final Duration patience;
  private final Map<String, JournalState> states = new States();
  private final Map<String, Turn> turns = new ConcurrentHashMap<>();

  /**
   * Creates a writer.
   *
   * @param patience how long a change is tried whose outcome Cassandra doesn't tell
   */
  JournalWriter(JournalTables tables, Duration patience) {
    this.tables = tables;
    this.patience = patience;
  }

  private static final class States extends LinkedHashMap<String, JournalState> {

    private static final long serialVersionUID = 1L;

    States() {
      super(16, 0.75f, true);
    }

    @Override
    protected boolean removeEldestEntry(Map.Entry<String, JournalState> eldest) {
      return size() > MOST_REMEMBERED;
    }
  }

  /** The threads of this process that are about to change one journal. */
  private static final class Turn {
    private final ReentrantLock lock = new ReentrantLock(true);
    private int threads;
  }

  /** Returns the last state that this process knows of. It can be an old one. */
  Optional<JournalState> remembered(String key) {
    synchronized (states) {
      return Optional.ofNullable(states.get(key));
    }
  }

  private void remember(String key, JournalState state) {
    synchronized (states) {
      states.put(key, state);
    }
  }

  /** Changes a journal that should exist. */
  Optional<JournalState> change(
      String key, Predicate<JournalState> allowed, Function<JournalState, JournalChange> change) {
    return change(key, JournalState.NONE, allowed, change);
  }

  /**
   * Changes a journal, as long as its state allows it.
   *
   * @param otherwise the state to begin with if this process doesn't know any
   * @param allowed tells by the state whether the change is possible
   * @param change makes the change that follows from a state
   * @return the new state, or nothing if the change isn't possible
   */
  Optional<JournalState> change(
      String key,
      JournalState otherwise,
      Predicate<JournalState> allowed,
      Function<JournalState, JournalChange> change) {
    Turn turn =
        turns.compute(
            key,
            (_, waiting) -> {
              Turn mine = waiting == null ? new Turn() : waiting;
              mine.threads++;
              return mine;
            });
    turn.lock.lock();
    try {
      return changeInTurn(key, otherwise, allowed, change);
    } finally {
      turn.lock.unlock();
      turns.computeIfPresent(
          key,
          (_, waiting) -> {
            waiting.threads--;
            return waiting.threads == 0 ? null : waiting;
          });
    }
  }

  private Optional<JournalState> changeInTurn(
      String key,
      JournalState otherwise,
      Predicate<JournalState> allowed,
      Function<JournalState, JournalChange> change) {
    // What was remembered is only good for a yes.
    JournalState state = remembered(key).filter(allowed).orElse(otherwise);
    if (!allowed.test(state)) {
      state = tables.read(key);
    }
    for (int lost = 0; allowed.test(state); lost++) {
      JournalChange wanted = change.apply(state);
      if (wanted.next().listed() && !state.listed()) {
        tables.list(key, wanted.next().start());
      }
      if (isMade(key, state, wanted)) {
        remember(key, wanted.next());
        return Optional.of(wanted.next());
      }
      pauseAfterLosing(lost);
      state = tables.read(key);
    }
    return Optional.empty();
  }

  /** Makes a change unless the state is another by now, and doesn't return before it is certain. */
  private boolean isMade(String key, JournalState state, JournalChange wanted) {
    long start = System.nanoTime();
    boolean certain = true;
    while (true) {
      try {
        return tables.replace(key, state, wanted) || (!certain && wasMade(key, state, wanted));
      } catch (QueryValidationException e) {
        throw e; // Cassandra refuses the change itself.
      } catch (DriverException e) {
        if (System.nanoTime() - start > patience.toNanos()) {
          throw e;
        }
        certain = false;
        LockSupport.parkNanos(BEFORE_TRYING_AGAIN.toNanos());
      }
    }
  }

  /** Others may have changed the journal since, so the state alone doesn't tell. */
  private boolean wasMade(String key, JournalState old, JournalChange wanted) {
    JournalState next = wanted.next();
    JournalState now = tables.read(key);
    boolean created = next.start() != old.start() && next.start() == now.start();
    return next.mark().equals(now.mark())
        || created
        || (wanted.entry() != null && tables.isEntryOf(key, next.last(), next.mark()));
  }

  private static void pauseAfterLosing(int lost) {
    long most = FIRST_PAUSE << Math.min(lost, MOST_DOUBLINGS);
    LockSupport.parkNanos(ThreadLocalRandom.current().nextLong(most));
  }
}
