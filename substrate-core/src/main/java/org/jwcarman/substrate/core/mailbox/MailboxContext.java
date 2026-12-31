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
package org.jwcarman.substrate.core.mailbox;

import java.time.Duration;
import org.jwcarman.substrate.core.lifecycle.ShutdownCoordinator;
import org.jwcarman.substrate.core.notifier.Notifier;
import org.jwcarman.substrate.core.subscription.FeederSupport;
import org.jwcarman.substrate.core.transform.PayloadTransformer;

/**
 * Shared infrastructure passed into every {@link DefaultMailbox} instance produced by a {@link
 * DefaultMailboxFactory}. Bundles dependencies that are factory-scoped (one per app) rather than
 * handle-scoped, keeping the {@code DefaultMailbox} constructor signature small.
 *
 * @param spi the mailbox SPI used for backend operations
 * @param transformer the payload transformer applied to value bytes on write and read
 * @param notifier the notifier used to publish and subscribe to mailbox events
 * @param pollInterval how long an idle subscription waits before it reads the backend again without
 *     having been notified
 * @param shutdownCoordinator the coordinator used to register subscription cancellers for clean
 *     shutdown
 */
public record MailboxContext(
    MailboxSpi spi,
    PayloadTransformer transformer,
    Notifier notifier,
    Duration pollInterval,
    ShutdownCoordinator shutdownCoordinator) {
  /** Rejects a poll interval that is not positive. */
  public MailboxContext {
    FeederSupport.requirePositive(pollInterval);
  }

  /**
   * Creates a context whose subscriptions poll at {@link FeederSupport#DEFAULT_POLL_INTERVAL}.
   *
   * @param spi the mailbox SPI used for backend operations
   * @param transformer the payload transformer applied to bytes on write and read
   * @param notifier the notifier used to publish and subscribe to mailbox events
   * @param shutdownCoordinator the coordinator used to register subscription cancellers for clean
   *     shutdown
   */
  public MailboxContext(
      MailboxSpi spi,
      PayloadTransformer transformer,
      Notifier notifier,
      ShutdownCoordinator shutdownCoordinator) {
    this(spi, transformer, notifier, FeederSupport.DEFAULT_POLL_INTERVAL, shutdownCoordinator);
  }
}
