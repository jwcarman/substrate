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
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jwcarman.substrate.NextResult;

/**
 * Decodes states on the thread that asks for them, not on the one that brings them: a slow codec
 * holds up only its own subscriber, a failing one ends only its own subscription, and subscribers
 * never share an object that they could change.
 *
 * @param <S> the type of the states as they arrive
 * @param <T> the type of the decoded values
 */
public final class DecodingHandoff<S, T> implements Handoff<T> {

  private static final Log log = LogFactory.getLog(DecodingHandoff.class);

  private final String source;
  private final Handoff<S> raw;
  private final Function<S, T> decode;
  private final Runnable leave;

  private final AtomicReference<NextResult<T>> failure = new AtomicReference<>();

  /**
   * Creates a handoff on top of the one that states are delivered to.
   *
   * @param source where the states come from, for the log, such as {@code "atom 'key'"}
   * @param raw receives the states and the end
   * @param decode turns a state into a value
   * @param leave run when a state can't be decoded, because nothing more is wanted then
   */
  public DecodingHandoff(String source, Handoff<S> raw, Function<S, T> decode, Runnable leave) {
    this.source = source;
    this.raw = raw;
    this.decode = decode;
    this.leave = leave;
  }

  /**
   * Waits for a state and decodes it. Decoding isn't part of the time that is waited, so a slow one
   * makes this take longer.
   */
  @Override
  public NextResult<T> poll(Duration timeout) {
    if (failure.get() != null) {
      return failure.get();
    }
    return switch (raw.poll(timeout)) {
      case NextResult.Value<S>(S state) -> decode(state);
      case NextResult.Timeout<S> _ -> new NextResult.Timeout<>();
      case NextResult.Completed<S> _ -> new NextResult.Completed<>();
      case NextResult.Expired<S> _ -> new NextResult.Expired<>();
      case NextResult.Deleted<S> _ -> new NextResult.Deleted<>();
      case NextResult.Cancelled<S> _ -> new NextResult.Cancelled<>();
      case NextResult.Errored<S>(Throwable cause) -> new NextResult.Errored<>(cause);
    };
  }

  private NextResult<T> decode(S state) {
    try {
      return new NextResult.Value<>(decode.apply(state));
    } catch (RuntimeException e) {
      // Without the exception: codecs quote what they can't read. The subscriber gets all of it.
      log.warn(
          "The value of "
              + source
              + " could not be decoded ("
              + e.getClass().getName()
              + "); the subscription ends");
      failure.set(new NextResult.Errored<>(e));
      leave.run();
      raw.error(e);
      return failure.get();
    }
  }

  /**
   * Not supported: states arrive at the underlying handoff.
   *
   * @throws UnsupportedOperationException always
   */
  @Override
  public void deliver(T value) {
    throw new UnsupportedOperationException("States are delivered before they are decoded");
  }

  @Override
  public void error(Throwable cause) {
    raw.error(cause);
  }

  @Override
  public void markCompleted() {
    raw.markCompleted();
  }

  @Override
  public void markExpired() {
    raw.markExpired();
  }

  @Override
  public void markDeleted() {
    raw.markDeleted();
  }

  @Override
  public void markCancelled() {
    raw.markCancelled();
  }
}
