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
import org.jwcarman.substrate.core.subscription.Observed;
import org.jwcarman.substrate.core.subscription.ReaderTimings;
import org.jwcarman.substrate.core.subscription.StateReaders;
import org.jwcarman.substrate.core.transform.PayloadTransformer;
import org.jwcarman.substrate.mailbox.MailboxExpiredException;

/**
 * Shared infrastructure passed into every {@link DefaultMailbox} instance produced by a {@link
 * DefaultMailboxFactory}. Bundles dependencies that are factory-scoped (one per app) rather than
 * handle-scoped, keeping the {@code DefaultMailbox} constructor signature small.
 *
 * @param spi the mailbox SPI used for backend operations
 * @param transformer the payload transformer applied to value bytes on write and read
 * @param notifier the notifier used to publish and subscribe to mailbox events
 * @param readers the shared readers of the mailboxes that have subscribers on this node
 * @param shutdownCoordinator the coordinator used to register subscription cancellers for clean
 *     shutdown
 */
public record MailboxContext(
    MailboxSpi spi,
    PayloadTransformer transformer,
    Notifier notifier,
    StateReaders<byte[]> readers,
    ShutdownCoordinator shutdownCoordinator) {

  /**
   * Creates a context whose readers poll at {@link ReaderTimings#DEFAULT_POLL_INTERVAL} and report
   * a failing backend after {@link ReaderTimings#DEFAULT_ERROR_AFTER}.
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
    this(
        spi,
        transformer,
        notifier,
        readers(
            spi, notifier, ReaderTimings.DEFAULT_POLL_INTERVAL, ReaderTimings.DEFAULT_ERROR_AFTER),
        shutdownCoordinator);
  }

  /**
   * Creates the registry of shared readers for a backend.
   *
   * @param spi the mailbox SPI to read
   * @param notifier announces changes to the readers
   * @param pollInterval how long an idle reader waits before it reads without having been notified
   * @param errorAfter how long reads may keep failing before subscriptions end with an error; zero
   *     ends them at the first failure
   * @return a registry without any readers
   */
  public static StateReaders<byte[]> readers(
      MailboxSpi spi, Notifier notifier, Duration pollInterval, Duration errorAfter) {
    return new StateReaders<>(
        "mailbox",
        key -> observe(spi, key),
        notifier::subscribeToMailbox,
        // A mailbox has only one value, which ends its reader: there is nothing to tell apart.
        value -> value,
        pollInterval,
        errorAfter);
  }

  private static Observed<byte[]> observe(MailboxSpi spi, String key) {
    try {
      return spi.get(key)
          .<Observed<byte[]>>map(Observed.Last::new)
          .orElseGet(Observed.Nothing::new);
    } catch (MailboxExpiredException _) {
      return new Observed.Gone<>();
    }
  }
}
