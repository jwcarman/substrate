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
import org.jwcarman.codec.CodecFactory;
import org.jwcarman.specular.TypeRef;
import org.jwcarman.substrate.core.lifecycle.ShutdownCoordinator;
import org.jwcarman.substrate.core.notifier.Notifier;
import org.jwcarman.substrate.core.subscription.ReaderTimings;
import org.jwcarman.substrate.core.transform.PayloadTransformer;
import org.jwcarman.substrate.core.ttl.TtlBounds;
import org.jwcarman.substrate.journal.Journal;
import org.jwcarman.substrate.journal.JournalFactory;

/** Default {@link JournalFactory}, creating and attaching {@link DefaultJournal} handles. */
public class DefaultJournalFactory implements JournalFactory {

  private final CodecFactory codecFactory;
  private final JournalContext context;

  /**
   * Creates a factory that hands out journal handles over the given backend, whose subscriptions
   * poll at {@link ReaderTimings#DEFAULT_POLL_INTERVAL}.
   *
   * @param journalSpi the backend implementation
   * @param codecFactory supplies per-type codecs
   * @param transformer applied to payload bytes on the way to and from the backend
   * @param notifier announces changes to subscribers
   * @param limits the subscription and TTL ceilings callers may request
   * @param shutdownCoordinator cancels this factory's subscriptions at context shutdown
   */
  public DefaultJournalFactory(
      JournalSpi journalSpi,
      CodecFactory codecFactory,
      PayloadTransformer transformer,
      Notifier notifier,
      JournalLimits limits,
      ShutdownCoordinator shutdownCoordinator) {
    this(
        journalSpi,
        codecFactory,
        transformer,
        notifier,
        limits,
        ReaderTimings.DEFAULT_POLL_INTERVAL,
        ReaderTimings.DEFAULT_ERROR_AFTER,
        shutdownCoordinator);
  }

  /**
   * Creates a factory that hands out journal handles over the given backend.
   *
   * @param journalSpi the backend implementation
   * @param codecFactory supplies per-type codecs
   * @param transformer applied to payload bytes on the way to and from the backend
   * @param notifier announces changes to subscribers
   * @param limits the subscription and TTL ceilings callers may request
   * @param pollInterval how long the reader of an idle journal waits before it reads the backend
   *     again without having been notified
   * @param errorAfter how long the backend's reads may keep failing before subscriptions end with
   *     an error; zero ends them at the first failure
   * @param shutdownCoordinator cancels this factory's subscriptions at context shutdown
   */
  public DefaultJournalFactory(
      JournalSpi journalSpi,
      CodecFactory codecFactory,
      PayloadTransformer transformer,
      Notifier notifier,
      JournalLimits limits,
      Duration pollInterval,
      Duration errorAfter,
      ShutdownCoordinator shutdownCoordinator) {
    this.codecFactory = codecFactory;
    this.context =
        new JournalContext(
            journalSpi,
            transformer,
            notifier,
            limits,
            new JournalReaders(journalSpi, notifier, pollInterval, errorAfter),
            shutdownCoordinator);
  }

  @Override
  public <T> Journal<T> create(String name, Class<T> type, Duration inactivityTtl) {
    validateInactivityTtl(inactivityTtl);
    String key = context.spi().journalKey(name);
    JournalRef journal = context.spi().create(key, inactivityTtl);
    return new DefaultJournal<>(context, journal, codecFactory.create(type));
  }

  @Override
  public <T> Journal<T> create(String name, TypeRef<T> typeRef, Duration inactivityTtl) {
    validateInactivityTtl(inactivityTtl);
    String key = context.spi().journalKey(name);
    JournalRef journal = context.spi().create(key, inactivityTtl);
    return new DefaultJournal<>(context, journal, codecFactory.create(typeRef));
  }

  @Override
  public <T> Journal<T> connect(String name, Class<T> type) {
    String key = context.spi().journalKey(name);
    return new DefaultJournal<>(context, key, codecFactory.create(type));
  }

  @Override
  public <T> Journal<T> connect(String name, TypeRef<T> typeRef) {
    String key = context.spi().journalKey(name);
    return new DefaultJournal<>(context, key, codecFactory.create(typeRef));
  }

  private void validateInactivityTtl(Duration inactivityTtl) {
    TtlBounds.requirePositiveAtMost(
        "Journal inactivity TTL", inactivityTtl, context.limits().maxInactivityTtl());
  }
}
