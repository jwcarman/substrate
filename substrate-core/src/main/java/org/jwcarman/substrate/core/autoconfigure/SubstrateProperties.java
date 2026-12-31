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
package org.jwcarman.substrate.core.autoconfigure;

import java.time.Duration;
import org.jwcarman.substrate.core.journal.JournalLimits;
import org.jwcarman.substrate.core.journal.JournalReaders;
import org.jwcarman.substrate.core.subscription.FeederSupport;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "substrate")
public record SubstrateProperties(
    AtomProperties atom,
    JournalProperties journal,
    MailboxProperties mailbox,
    FailureProperties subscription) {

  public SubstrateProperties {
    if (atom == null) atom = new AtomProperties(null, null, null);
    if (journal == null) journal = new JournalProperties(null, null, null, null, null);
    if (mailbox == null) mailbox = new MailboxProperties(null, null, null);
    if (subscription == null) subscription = new FailureProperties(null);
  }

  /**
   * What subscriptions do when the backend fails.
   *
   * @param errorAfter how long reads may keep failing before subscriptions end with an error; zero
   *     ends them at the first failure
   */
  public record FailureProperties(Duration errorAfter) {
    public FailureProperties {
      if (errorAfter == null) errorAfter = JournalReaders.DEFAULT_ERROR_AFTER;
      if (errorAfter.isNegative()) {
        throw new IllegalArgumentException("errorAfter must not be negative: " + errorAfter);
      }
    }
  }

  public record AtomProperties(
      Duration maxTtl, SweepProperties sweep, PollingProperties subscription) {
    public AtomProperties {
      if (maxTtl == null) maxTtl = Duration.ofHours(24);
      if (sweep == null) sweep = SweepProperties.defaults();
      if (subscription == null) subscription = new PollingProperties(null);
    }
  }

  public record JournalProperties(
      Duration maxInactivityTtl,
      Duration maxRetentionTtl,
      Duration maxEntryTtl,
      SweepProperties sweep,
      SubscriptionProperties subscription) {
    public JournalProperties {
      if (maxInactivityTtl == null) maxInactivityTtl = JournalLimits.DEFAULT_MAX_INACTIVITY_TTL;
      if (maxRetentionTtl == null) maxRetentionTtl = JournalLimits.DEFAULT_MAX_RETENTION_TTL;
      if (maxEntryTtl == null) maxEntryTtl = JournalLimits.DEFAULT_MAX_ENTRY_TTL;
      if (sweep == null) sweep = SweepProperties.defaults();
      if (subscription == null) {
        subscription =
            new SubscriptionProperties(JournalLimits.DEFAULT_SUBSCRIPTION_QUEUE_CAPACITY, null);
      }
    }
  }

  public record SubscriptionProperties(int queueCapacity, Duration pollInterval) {
    public SubscriptionProperties {
      if (queueCapacity <= 0) {
        throw new IllegalArgumentException("queueCapacity must be positive: " + queueCapacity);
      }
      if (pollInterval == null) pollInterval = FeederSupport.DEFAULT_POLL_INTERVAL;
      FeederSupport.requirePositive(pollInterval);
    }
  }

  public record PollingProperties(Duration pollInterval) {
    public PollingProperties {
      if (pollInterval == null) pollInterval = FeederSupport.DEFAULT_POLL_INTERVAL;
      FeederSupport.requirePositive(pollInterval);
    }
  }

  public record MailboxProperties(
      Duration maxTtl, SweepProperties sweep, PollingProperties subscription) {
    public MailboxProperties {
      if (maxTtl == null) maxTtl = Duration.ofMinutes(30);
      if (sweep == null) sweep = SweepProperties.defaults();
      if (subscription == null) subscription = new PollingProperties(null);
    }
  }

  public record SweepProperties(boolean enabled, Duration interval, int batchSize) {
    public SweepProperties {
      if (interval == null) interval = Duration.ofMinutes(1);
      if (batchSize <= 0) batchSize = 1000;
    }

    public static SweepProperties defaults() {
      return new SweepProperties(true, null, 0);
    }
  }
}
