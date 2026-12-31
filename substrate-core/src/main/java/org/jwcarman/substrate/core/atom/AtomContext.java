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
package org.jwcarman.substrate.core.atom;

import java.time.Duration;
import org.jwcarman.substrate.core.lifecycle.ShutdownCoordinator;
import org.jwcarman.substrate.core.notifier.Notifier;
import org.jwcarman.substrate.core.subscription.Observed;
import org.jwcarman.substrate.core.subscription.ReaderTimings;
import org.jwcarman.substrate.core.subscription.StateReaders;
import org.jwcarman.substrate.core.transform.PayloadTransformer;
import org.jwcarman.substrate.core.ttl.TtlBounds;

/**
 * Shared infrastructure passed into every {@link DefaultAtom} instance produced by a {@link
 * DefaultAtomFactory}. Bundles dependencies that are factory-scoped (one per app) rather than
 * handle-scoped, keeping the {@code DefaultAtom} constructor signature small.
 *
 * @param spi the atom SPI used for backend operations
 * @param transformer the payload transformer applied to value bytes on write and read
 * @param notifier the notifier used to publish and subscribe to atom events
 * @param maxTtl the maximum TTL a caller may request when setting or touching an atom
 * @param readers the shared readers of the atoms that have subscribers on this node
 * @param shutdownCoordinator the coordinator used to register subscription cancellers for clean
 *     shutdown
 */
public record AtomContext(
    AtomSpi spi,
    PayloadTransformer transformer,
    Notifier notifier,
    Duration maxTtl,
    StateReaders<RawAtom> readers,
    ShutdownCoordinator shutdownCoordinator) {

  /**
   * Creates a context whose readers poll at {@link ReaderTimings#DEFAULT_POLL_INTERVAL} and report
   * a failing backend after {@link ReaderTimings#DEFAULT_ERROR_AFTER}.
   *
   * @param spi the atom SPI used for backend operations
   * @param transformer the payload transformer applied to bytes on write and read
   * @param notifier the notifier used to publish and subscribe to atom events
   * @param maxTtl the maximum TTL a caller may request when setting or touching an atom
   * @param shutdownCoordinator the coordinator used to register subscription cancellers for clean
   *     shutdown
   */
  public AtomContext(
      AtomSpi spi,
      PayloadTransformer transformer,
      Notifier notifier,
      Duration maxTtl,
      ShutdownCoordinator shutdownCoordinator) {
    this(
        spi,
        transformer,
        notifier,
        maxTtl,
        readers(
            spi, notifier, ReaderTimings.DEFAULT_POLL_INTERVAL, ReaderTimings.DEFAULT_ERROR_AFTER),
        shutdownCoordinator);
  }

  /**
   * Creates the registry of shared readers for a backend.
   *
   * @param spi the atom SPI to read
   * @param notifier announces changes to the readers
   * @param pollInterval how long an idle reader waits before it reads without having been notified
   * @param errorAfter how long reads may keep failing before subscriptions end with an error; zero
   *     ends them at the first failure
   * @return a registry without any readers
   */
  public static StateReaders<RawAtom> readers(
      AtomSpi spi, Notifier notifier, Duration pollInterval, Duration errorAfter) {
    return new StateReaders<>(
        "atom",
        key -> observe(spi, key),
        notifier::subscribeToAtom,
        RawAtom::token,
        pollInterval,
        errorAfter);
  }

  private static Observed<RawAtom> observe(AtomSpi spi, String key) {
    return spi.read(key)
        .<Observed<RawAtom>>map(Observed.Current::new)
        .orElseGet(Observed.Gone::new);
  }

  /**
   * Validates a caller-supplied atom TTL against both bounds.
   *
   * <p>The lower bound is exclusive: a zero or negative TTL is rejected rather than passed down to
   * the backend, because backends disagree violently about what a non-positive lease means. See
   * {@link TtlBounds} for the details.
   *
   * @param ttl the requested time-to-live
   * @throws IllegalArgumentException if {@code ttl} is zero, negative, or greater than {@link
   *     #maxTtl()}
   */
  public void validateTtl(Duration ttl) {
    TtlBounds.requirePositiveAtMost("Atom TTL", ttl, maxTtl);
  }
}
