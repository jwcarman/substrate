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
package org.jwcarman.substrate.nats.journal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.core.journal.JournalRef;

@DisplayNameGeneration(ReplaceUnderscores.class)
class JournalPositionsTest {

  private static final JournalRef JOURNAL = new JournalRef("a", "1");
  private static final Instant DEADLINE = Instant.parse("2026-12-31T12:00:00Z");
  private static final Duration INACTIVITY = Duration.ofSeconds(10);

  private final AtomicLong nanos = new AtomicLong(-7);
  private final JournalPositions positions = new JournalPositions(2, nanos::get);

  @Test
  void the_latest_message_is_remembered_until_half_the_inactivity_ttl_has_passed() {
    positions.remember(JOURNAL, 5, INACTIVITY, positions.now(), DEADLINE);

    nanos.addAndGet(Duration.ofSeconds(5).toNanos() - 1);
    assertThat(positions.of(JOURNAL))
        .hasValueSatisfying(position -> {
          assertThat(position.sequence()).isEqualTo(5);
          assertThat(position.deadline()).isEqualTo(DEADLINE);
        });

    nanos.addAndGet(1);
    assertThat(positions.of(JOURNAL)).isEmpty();
  }

  @Test
  void without_an_inactivity_ttl_it_is_remembered_for_ever() {
    positions.remember(JOURNAL, 5, Duration.ZERO, positions.now(), DEADLINE);

    nanos.addAndGet(Duration.ofDays(365).toNanos());

    assertThat(positions.of(JOURNAL)).isPresent();
  }

  @Test
  void a_forgotten_one_is_gone() {
    positions.remember(JOURNAL, 5, INACTIVITY, positions.now(), DEADLINE);

    positions.forget(JOURNAL);

    assertThat(positions.of(JOURNAL)).isEmpty();
  }

  @Test
  void only_the_journals_used_last_are_remembered() {
    JournalRef second = new JournalRef("b", "2");
    JournalRef third = new JournalRef("c", "3");
    positions.remember(JOURNAL, 1, INACTIVITY, positions.now(), DEADLINE);
    positions.remember(second, 2, INACTIVITY, positions.now(), DEADLINE);
    positions.of(JOURNAL);

    positions.remember(third, 3, INACTIVITY, positions.now(), DEADLINE);

    assertThat(positions.of(JOURNAL)).isPresent();
    assertThat(positions.of(third)).isPresent();
    assertThat(positions.of(second)).isEmpty();
  }

  @Test
  void threads_take_turns() throws Exception {
    AtomicInteger inside = new AtomicInteger();
    AtomicInteger most = new AtomicInteger();

    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      IntStream.range(0, 20)
          .forEach(_ ->
              executor.submit(() ->
                  positions.inTurn(
                      JOURNAL,
                      () -> {
                        most.accumulateAndGet(inside.incrementAndGet(), Math::max);
                        Thread.yield();
                        return inside.decrementAndGet();
                      })));
    }

    assertThat(most).hasValue(1);
  }

  @Test
  void a_waiting_thread_is_not_overtaken_again_and_again() {
    AtomicInteger turns = new AtomicInteger();
    AtomicInteger longestWait = new AtomicInteger();

    try (ExecutorService executor = Executors.newFixedThreadPool(8)) {
      for (int thread = 0; thread < 8; thread++) {
        executor.submit(() -> {
          for (int i = 0; i < 1_000; i++) {
            int before = turns.get();
            positions.inTurn(
                JOURNAL,
                () -> {
                  LockSupport.parkNanos(50_000); // About as long as an append.
                  return longestWait.accumulateAndGet(turns.incrementAndGet() - before, Math::max);
                });
          }
        });
      }
    }

    assertThat(turns).hasValue(8_000);
    assertThat(longestWait).hasValueLessThan(200); // Usually 8, or some more on a busy machine.
  }

  @Test
  void a_thread_goes_on_without_its_turn_if_another_takes_too_long() throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch leave = new CountDownLatch(1);
    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      executor.submit(() ->
          positions.inTurn(
              JOURNAL,
              () -> {
                entered.countDown();
                return await(leave);
              }));
      entered.await();

      Future<String> second = executor.submit(() -> positions.inTurn(JOURNAL, () -> "done"));

      assertThat(second.get(10, TimeUnit.SECONDS)).isEqualTo("done");
      leave.countDown();
    }
  }

  @Test
  void a_waiting_thread_can_be_interrupted() {
    Thread.currentThread().interrupt();

    assertThatExceptionOfType(IllegalStateException.class)
        .isThrownBy(() -> positions.inTurn(JOURNAL, () -> "done"))
        .withMessageContaining("Interrupted");
    assertThat(Thread.interrupted()).isTrue();
  }

  private static boolean await(CountDownLatch latch) {
    try {
      return latch.await(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }
}
