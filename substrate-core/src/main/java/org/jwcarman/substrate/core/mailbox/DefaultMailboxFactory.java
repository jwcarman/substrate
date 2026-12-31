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
import org.jwcarman.codec.CodecFactory;
import org.jwcarman.specular.TypeRef;
import org.jwcarman.substrate.core.lifecycle.ShutdownCoordinator;
import org.jwcarman.substrate.core.notifier.Notifier;
import org.jwcarman.substrate.core.subscription.ReaderTimings;
import org.jwcarman.substrate.core.transform.PayloadTransformer;
import org.jwcarman.substrate.core.ttl.TtlBounds;
import org.jwcarman.substrate.mailbox.Mailbox;
import org.jwcarman.substrate.mailbox.MailboxFactory;

/** Default {@link MailboxFactory}, creating and attaching {@link DefaultMailbox} handles. */
public class DefaultMailboxFactory implements MailboxFactory {

  private final CodecFactory codecFactory;
  private final Duration maxTtl;
  private final MailboxContext context;

  /**
   * Creates a factory that hands out mailbox handles over the given backend, whose subscriptions
   * poll at {@link ReaderTimings#DEFAULT_POLL_INTERVAL}.
   *
   * @param mailboxSpi the backend implementation
   * @param codecFactory supplies per-type codecs
   * @param transformer applied to payload bytes on the way to and from the backend
   * @param notifier announces changes to subscribers
   * @param maxTtl the TTL ceiling callers may request
   * @param shutdownCoordinator cancels this factory's subscriptions at context shutdown
   */
  public DefaultMailboxFactory(
      MailboxSpi mailboxSpi,
      CodecFactory codecFactory,
      PayloadTransformer transformer,
      Notifier notifier,
      Duration maxTtl,
      ShutdownCoordinator shutdownCoordinator) {
    this(
        mailboxSpi,
        codecFactory,
        transformer,
        notifier,
        maxTtl,
        ReaderTimings.DEFAULT_POLL_INTERVAL,
        shutdownCoordinator);
  }

  /**
   * Creates a factory that hands out mailbox handles over the given backend, whose subscriptions
   * end with an error once reads have failed for {@link ReaderTimings#DEFAULT_ERROR_AFTER}.
   *
   * @param mailboxSpi the backend implementation
   * @param codecFactory supplies per-type codecs
   * @param transformer applied to payload bytes on the way to and from the backend
   * @param notifier announces changes to subscribers
   * @param maxTtl the TTL ceiling callers may request
   * @param pollInterval how long an idle subscription waits before it reads the backend again
   *     without having been notified
   * @param shutdownCoordinator cancels this factory's subscriptions at context shutdown
   */
  public DefaultMailboxFactory(
      MailboxSpi mailboxSpi,
      CodecFactory codecFactory,
      PayloadTransformer transformer,
      Notifier notifier,
      Duration maxTtl,
      Duration pollInterval,
      ShutdownCoordinator shutdownCoordinator) {
    this(
        mailboxSpi,
        codecFactory,
        transformer,
        notifier,
        maxTtl,
        pollInterval,
        ReaderTimings.DEFAULT_ERROR_AFTER,
        shutdownCoordinator);
  }

  /**
   * Creates a factory that hands out mailbox handles over the given backend.
   *
   * @param mailboxSpi the backend implementation
   * @param codecFactory supplies per-type codecs
   * @param transformer applied to payload bytes on the way to and from the backend
   * @param notifier announces changes to subscribers
   * @param maxTtl the TTL ceiling callers may request
   * @param pollInterval how long an idle subscription waits before it reads the backend again
   *     without having been notified
   * @param errorAfter how long the backend's reads may keep failing before subscriptions end with
   *     an error; zero ends them at the first failure
   * @param shutdownCoordinator cancels this factory's subscriptions at context shutdown
   */
  public DefaultMailboxFactory(
      MailboxSpi mailboxSpi,
      CodecFactory codecFactory,
      PayloadTransformer transformer,
      Notifier notifier,
      Duration maxTtl,
      Duration pollInterval,
      Duration errorAfter,
      ShutdownCoordinator shutdownCoordinator) {
    this.codecFactory = codecFactory;
    this.maxTtl = maxTtl;
    this.context =
        new MailboxContext(
            mailboxSpi,
            transformer,
            notifier,
            MailboxContext.readers(mailboxSpi, notifier, pollInterval, errorAfter),
            shutdownCoordinator);
  }

  @Override
  public <T> Mailbox<T> create(String name, Class<T> type, Duration ttl) {
    validateTtl(ttl);
    String key = context.spi().mailboxKey(name);
    context.spi().create(key, ttl);
    return new DefaultMailbox<>(context, key, codecFactory.create(type), false);
  }

  @Override
  public <T> Mailbox<T> create(String name, TypeRef<T> typeRef, Duration ttl) {
    validateTtl(ttl);
    String key = context.spi().mailboxKey(name);
    context.spi().create(key, ttl);
    return new DefaultMailbox<>(context, key, codecFactory.create(typeRef), false);
  }

  @Override
  public <T> Mailbox<T> connect(String name, Class<T> type) {
    String key = context.spi().mailboxKey(name);
    return new DefaultMailbox<>(context, key, codecFactory.create(type), true);
  }

  @Override
  public <T> Mailbox<T> connect(String name, TypeRef<T> typeRef) {
    String key = context.spi().mailboxKey(name);
    return new DefaultMailbox<>(context, key, codecFactory.create(typeRef), true);
  }

  private void validateTtl(Duration ttl) {
    TtlBounds.requirePositiveAtMost("Mailbox TTL", ttl, maxTtl);
  }
}
