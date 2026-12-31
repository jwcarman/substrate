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

/**
 * Keeps track of reads that fail one after another: when to try again, and whether they have failed
 * for longer than a subscriber should wait. Times are values of {@link System#nanoTime()}. Not safe
 * for use by several threads at once.
 */
public final class Outage {

  private static final Duration LONGEST_WAIT = Duration.ofSeconds(5);

  private final Duration errorAfter;
  private int failures;
  private long since;

  /**
   * Creates a tracker that has seen no failure.
   *
   * @param errorAfter how long reads may keep failing; zero allows none
   */
  public Outage(Duration errorAfter) {
    this.errorAfter = errorAfter;
  }

  /**
   * Records a failed read.
   *
   * @param nowNanos the current time
   * @return how long to wait before the next try: 1, 2 and 4 seconds, and then always 5
   */
  public Duration failed(long nowNanos) {
    if (failures == 0) {
      since = nowNanos;
    }
    Duration wait = failures < 3 ? Duration.ofSeconds(1L << failures) : LONGEST_WAIT;
    failures = Math.min(failures + 1, 3);
    return wait;
  }

  /** Records a successful read, which ends the outage if there was one. */
  public void succeeded() {
    failures = 0;
  }

  /**
   * Returns whether reads are failing at all.
   *
   * @return {@code true} from the first failure until the next success
   */
  public boolean isOngoing() {
    return failures > 0;
  }

  /**
   * Returns whether the outage has lasted longer than a subscriber should wait, counted from the
   * first failure or from when the subscriber registered, whichever was later.
   *
   * @param registeredAtNanos when the subscriber registered
   * @param nowNanos the current time
   * @return {@code true} if that subscriber should be told
   */
  public boolean isTooLongFor(long registeredAtNanos, long nowNanos) {
    if (failures == 0) {
      return false;
    }
    long waited = Math.min(nowNanos - since, nowNanos - registeredAtNanos);
    return waited >= errorAfter.toNanos();
  }
}
