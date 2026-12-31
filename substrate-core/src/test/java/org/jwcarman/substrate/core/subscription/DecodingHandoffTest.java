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
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.jwcarman.substrate.NextResult;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@DisplayNameGeneration(ReplaceUnderscores.class)
@ExtendWith(OutputCaptureExtension.class)
class DecodingHandoffTest {

  private static final Duration SOON = Duration.ofSeconds(10);

  private final SingleSlotHandoff<Integer> raw = new SingleSlotHandoff<>();
  private final AtomicInteger left = new AtomicInteger();

  @Test
  void decodes_on_the_calling_thread() {
    var decodedOn = new AtomicReference<Thread>();
    var handoff =
        decoding(number -> {
          decodedOn.set(Thread.currentThread());
          return "number " + number;
        });
    raw.deliver(7);
    assertThat(decodedOn).hasNullValue();

    assertThat(handoff.poll(SOON)).isEqualTo(new NextResult.Value<>("number 7"));

    assertThat(decodedOn).hasValue(Thread.currentThread());
    assertThat(left).hasValue(0);
  }

  @Test
  void waits_no_longer_than_asked() {
    assertThat(decoding(String::valueOf).poll(Duration.ofMillis(20)))
        .isInstanceOf(NextResult.Timeout.class);
  }

  @Test
  void a_failed_decoding_ends_the_subscription_and_leaves() {
    var cause = new IllegalStateException("not a number");
    var handoff = failing(cause);
    raw.deliver(7);

    assertThat(handoff.poll(SOON)).isEqualTo(new NextResult.Errored<>(cause));

    assertThat(left).hasValue(1);
    raw.deliver(8);
    assertThat(handoff.poll(SOON)).isEqualTo(new NextResult.Errored<>(cause));
    assertThat(left).hasValue(1);
  }

  @Test
  void a_failed_decoding_is_logged_without_what_the_value_was(CapturedOutput output) {
    var handoff = failing(new IllegalStateException("unexpected token 'secret'"));
    raw.deliver(7);

    handoff.poll(SOON);

    assertThat(output).contains("number 'n'", "IllegalStateException").doesNotContain("secret");
  }

  @Test
  void a_failed_decoding_stays_the_result_after_another_end() {
    var cause = new IllegalStateException("not a number");
    var handoff = failing(cause);
    raw.deliver(7);
    raw.markDeleted();

    assertThat(handoff.poll(SOON)).isEqualTo(new NextResult.Errored<>(cause));
    assertThat(handoff.poll(SOON)).isEqualTo(new NextResult.Errored<>(cause));
  }

  @Test
  void a_deletion_is_not_held_up_by_a_slow_decoding() throws Exception {
    var decoding = new CountDownLatch(1);
    var released = new CompletableFuture<String>();
    var handoff =
        decoding(_ -> {
          decoding.countDown();
          return released.join();
        });
    raw.deliver(7);
    var polled = CompletableFuture.supplyAsync(() -> handoff.poll(SOON));
    assertThat(decoding.await(10, TimeUnit.SECONDS)).isTrue();

    CompletableFuture.runAsync(raw::markDeleted).get(10, TimeUnit.SECONDS);
    released.complete("seven");

    assertThat(polled.get(10, TimeUnit.SECONDS)).isEqualTo(new NextResult.Value<>("seven"));
    assertThat(handoff.poll(SOON)).isInstanceOf(NextResult.Deleted.class);
  }

  static Stream<Arguments> ends() {
    return Stream.of(
        end(Handoff::markCompleted, NextResult.Completed.class),
        end(Handoff::markExpired, NextResult.Expired.class),
        end(Handoff::markDeleted, NextResult.Deleted.class),
        end(Handoff::markCancelled, NextResult.Cancelled.class),
        end(handoff -> handoff.error(new IllegalStateException()), NextResult.Errored.class));
  }

  private static Arguments end(Consumer<Handoff<?>> mark, Class<?> result) {
    return Arguments.of(mark, result);
  }

  @ParameterizedTest
  @MethodSource("ends")
  void ends_pass_through(Consumer<Handoff<?>> mark, Class<?> result) {
    var handoff = decoding(String::valueOf);

    mark.accept(handoff);

    assertThat(handoff.poll(SOON)).isInstanceOf(result);
    assertThat(raw.isTerminated()).isTrue();
  }

  @Test
  void takes_no_decoded_values() {
    var handoff = decoding(String::valueOf);
    assertThatThrownBy(() -> handoff.deliver("seven"))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  private DecodingHandoff<Integer, String> decoding(Function<Integer, String> decode) {
    return new DecodingHandoff<>("number 'n'", raw, decode, left::incrementAndGet);
  }

  private DecodingHandoff<Integer, String> failing(RuntimeException cause) {
    return decoding(_ -> {
      throw cause;
    });
  }
}
