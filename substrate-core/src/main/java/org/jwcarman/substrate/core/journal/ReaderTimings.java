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
package org.jwcarman.substrate.core.journal;

import java.time.Duration;
import org.jwcarman.substrate.core.subscription.FeederSupport;

/**
 * How long the parts of a shared reader wait.
 *
 * @param pollInterval how long an idle reader waits before it reads without having been notified
 * @param errorAfter how long reads may keep failing before subscribers are told
 * @param keepFor how long an entry is kept in memory for subscribers that haven't taken it yet
 * @param deletionWait how long a missing journal may still turn out to have been deleted
 */
record ReaderTimings(
    Duration pollInterval, Duration errorAfter, Duration keepFor, Duration deletionWait) {

  private static final Duration KEEP_FOR = Duration.ofSeconds(5);
  private static final Duration DELETION_WAIT = Duration.ofMillis(250);

  ReaderTimings {
    FeederSupport.requirePositive(pollInterval);
    if (errorAfter.isNegative()) {
      throw new IllegalArgumentException("errorAfter must not be negative: " + errorAfter);
    }
  }

  static ReaderTimings of(Duration pollInterval, Duration errorAfter) {
    return new ReaderTimings(pollInterval, errorAfter, KEEP_FOR, DELETION_WAIT);
  }
}
