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
package org.jwcarman.substrate.dynamodb.journal;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;

/**
 * The chains of links, one for each journal. Whoever wants to change a journal adds the link after
 * the newest one it knows. That fails if somebody else was faster, so all changes of a journal take
 * turns, and each follows from the one before.
 *
 * <p>That makes it safe to remember the newest link: a link that isn't the newest any more can't be
 * followed. It is safe only as long as the last link of an ended journal is there, which is much
 * longer than anything is remembered, and as long as no link goes that is young enough to come
 * right after a remembered one.
 */
final class JournalChain {

  /** Links that are younger than this may still be taken for the newest. */
  static final Duration YOUNG = Duration.ofMinutes(1);

  private static final Duration REMEMBERED = Duration.ofSeconds(10);
  private static final int MOST_REMEMBERED = 10_000;

  private final JournalTable table;
  private final Map<String, Remembered> newest = new NewestLinks();
  private final Map<String, Turn> turns = new ConcurrentHashMap<>();

  JournalChain(JournalTable table) {
    this.table = table;
  }

  private record Remembered(JournalLink link, long since) {}

  private static final class NewestLinks extends LinkedHashMap<String, Remembered> {

    private static final long serialVersionUID = 1L;

    NewestLinks() {
      super(16, 0.75f, true);
    }

    @Override
    protected boolean removeEldestEntry(Map.Entry<String, Remembered> eldest) {
      return size() > MOST_REMEMBERED;
    }
  }

  /** The threads of this node that are about to append to one journal. */
  private static final class Turn {
    private final ReentrantLock lock = new ReentrantLock(true);
    private int threads;
  }

  /** Reads a journal's newest link. */
  Optional<JournalLink> newest(String token) {
    Optional<JournalLink> link =
        table.links(token, 1, Long.MAX_VALUE, false, 1).links().stream().findFirst();
    link.ifPresent(found -> remember(token, found));
    return link;
  }

  /** Notes that a link was the newest just now. */
  void remember(String token, JournalLink link) {
    Remembered now = new Remembered(link.withoutData(), System.nanoTime());
    synchronized (newest) {
      newest.merge(
          token, now, (old, next) -> old.link().number() > next.link().number() ? old : next);
    }
  }

  /** Returns the link that was the newest a short time ago. */
  Optional<JournalLink> remembered(String token) {
    synchronized (newest) {
      return Optional.ofNullable(newest.get(token))
          .filter(found -> System.nanoTime() - found.since() < REMEMBERED.toNanos())
          .map(Remembered::link);
    }
  }

  /**
   * Adds a link, as long as the newest one allows it.
   *
   * @param allowed tells by the newest link whether the change is possible
   * @param next makes the link that follows another
   * @return the link that was added, or nothing if the newest one doesn't allow it
   */
  Optional<JournalLink> add(
      String token, Predicate<JournalLink> allowed, UnaryOperator<JournalLink> next) {
    Turn turn =
        turns.compute(
            token,
            (_, waiting) -> {
              Turn mine = waiting == null ? new Turn() : waiting;
              mine.threads++;
              return mine;
            });
    turn.lock.lock();
    try {
      // What was remembered is only good for a yes. So is the link that has the wanted number, as
      // there can be more after it.
      Optional<JournalLink> last = remembered(token).filter(allowed).or(() -> newest(token));
      while (last.filter(allowed).isPresent()) {
        JournalLink wanted = next.apply(last.get());
        JournalLink added = table.add(token, wanted);
        if (added.mark().equals(wanted.mark())) {
          remember(token, added);
          return Optional.of(added);
        }
        last = newest(token);
      }
      return Optional.empty();
    } finally {
      turn.lock.unlock();
      turns.computeIfPresent(
          token,
          (_, waiting) -> {
            waiting.threads--;
            return waiting.threads == 0 ? null : waiting;
          });
    }
  }

  /**
   * Makes sure that an ended journal stays so, whatever the clocks of other nodes say.
   *
   * @param first the number of the journal's first link, which it may not have yet
   * @return the journal's newest link, which is one of a kind that ends it unless it lives
   */
  JournalLink bury(String token, long first) {
    JournalLink last = newest(token).orElseGet(() -> table.add(token, JournalLink.gone(first)));
    while (last.kind() != JournalLink.Kind.GONE && !last.isLive()) {
      last = table.add(token, last.thenGone());
    }
    remember(token, last);
    return last;
  }
}
