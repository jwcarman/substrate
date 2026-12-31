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
 * How long the parts of a shared reader wait.
 *
 * @param pollInterval how long an idle reader waits before it reads without having been notified
 * @param errorAfter how long reads may keep failing before subscribers are told; zero tells them at
 *     the first failure
 * @param keepFor how long a journal entry is kept in memory for subscribers that haven't taken it
 *     yet
 * @param deletionWait how long something missing may still turn out to have been deleted
 */
public record ReaderTimings(
    Duration pollInterval, Duration errorAfter, Duration keepFor, Duration deletionWait) {

  /** How long an idle reader waits before it reads again, unless configured otherwise. */
  public static final Duration DEFAULT_POLL_INTERVAL = Duration.ofSeconds(1);

  /** How long reads may keep failing before subscribers are told, unless configured otherwise. */
  public static final Duration DEFAULT_ERROR_AFTER = Duration.ofSeconds(30);

  /** Longer than any reader lives, and still short enough to add to a time in nanoseconds. */
  private static final Duration LONGEST = Duration.ofDays(36_500);

  private static final Duration KEEP_FOR = Duration.ofSeconds(5);
  private static final Duration DELETION_WAIT = Duration.ofMillis(250);

  /**
   * Rejects times that no reader could work with, and shortens those that are too long to count in
   * nanoseconds.
   */
  public ReaderTimings {
    requirePositive(pollInterval);
    if (errorAfter.isNegative()) {
      throw new IllegalArgumentException("errorAfter must not be negative: " + errorAfter);
    }
    pollInterval = countable(pollInterval);
    errorAfter = countable(errorAfter);
    keepFor = countable(keepFor);
    deletionWait = countable(deletionWait);
  }

  private static Duration countable(Duration time) {
    return time.compareTo(LONGEST) > 0 ? LONGEST : time;
  }

  /**
   * Creates timings with the given settings, and the usual values for the rest.
   *
   * @param pollInterval how long an idle reader waits before it reads without having been notified
   * @param errorAfter how long reads may keep failing before subscribers are told
   * @return the timings
   */
  public static ReaderTimings of(Duration pollInterval, Duration errorAfter) {
    return new ReaderTimings(pollInterval, errorAfter, KEEP_FOR, DELETION_WAIT);
  }

  /**
   * Validates a poll interval. Zero or less would have every idle reader read in a tight loop.
   *
   * @param pollInterval the interval to check
   * @return the same interval
   * @throws IllegalArgumentException if {@code pollInterval} is zero or negative
   */
  public static Duration requirePositive(Duration pollInterval) {
    if (!pollInterval.isPositive()) {
      throw new IllegalArgumentException("pollInterval must be positive: " + pollInterval);
    }
    return pollInterval;
  }
}
