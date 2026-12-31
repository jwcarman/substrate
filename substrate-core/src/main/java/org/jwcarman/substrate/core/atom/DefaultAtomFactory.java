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
import org.jwcarman.codec.Codec;
import org.jwcarman.codec.CodecFactory;
import org.jwcarman.specular.TypeRef;
import org.jwcarman.substrate.atom.Atom;
import org.jwcarman.substrate.atom.AtomFactory;
import org.jwcarman.substrate.core.lifecycle.ShutdownCoordinator;
import org.jwcarman.substrate.core.notifier.Notifier;
import org.jwcarman.substrate.core.subscription.ReaderTimings;
import org.jwcarman.substrate.core.transform.PayloadTransformer;

/** Default {@link AtomFactory}, creating and attaching {@link DefaultAtom} handles. */
public class DefaultAtomFactory implements AtomFactory {

  private final CodecFactory codecFactory;
  private final AtomContext context;

  /**
   * Creates a factory that hands out atom handles over the given backend, whose subscriptions poll
   * at {@link ReaderTimings#DEFAULT_POLL_INTERVAL}.
   *
   * @param atomSpi the backend implementation
   * @param codecFactory supplies per-type codecs
   * @param transformer applied to payload bytes on the way to and from the backend
   * @param notifier announces changes to subscribers
   * @param maxTtl the TTL ceiling callers may request
   * @param shutdownCoordinator cancels this factory's subscriptions at context shutdown
   */
  public DefaultAtomFactory(
      AtomSpi atomSpi,
      CodecFactory codecFactory,
      PayloadTransformer transformer,
      Notifier notifier,
      Duration maxTtl,
      ShutdownCoordinator shutdownCoordinator) {
    this(
        atomSpi,
        codecFactory,
        transformer,
        notifier,
        maxTtl,
        ReaderTimings.DEFAULT_POLL_INTERVAL,
        shutdownCoordinator);
  }

  /**
   * Creates a factory that hands out atom handles over the given backend, whose subscriptions end
   * with an error once reads have failed for {@link ReaderTimings#DEFAULT_ERROR_AFTER}.
   *
   * @param atomSpi the backend implementation
   * @param codecFactory supplies per-type codecs
   * @param transformer applied to payload bytes on the way to and from the backend
   * @param notifier announces changes to subscribers
   * @param maxTtl the TTL ceiling callers may request
   * @param pollInterval how long an idle subscription waits before it reads the backend again
   *     without having been notified
   * @param shutdownCoordinator cancels this factory's subscriptions at context shutdown
   */
  public DefaultAtomFactory(
      AtomSpi atomSpi,
      CodecFactory codecFactory,
      PayloadTransformer transformer,
      Notifier notifier,
      Duration maxTtl,
      Duration pollInterval,
      ShutdownCoordinator shutdownCoordinator) {
    this(
        atomSpi,
        codecFactory,
        transformer,
        notifier,
        maxTtl,
        pollInterval,
        ReaderTimings.DEFAULT_ERROR_AFTER,
        shutdownCoordinator);
  }

  /**
   * Creates a factory that hands out atom handles over the given backend.
   *
   * @param atomSpi the backend implementation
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
  public DefaultAtomFactory(
      AtomSpi atomSpi,
      CodecFactory codecFactory,
      PayloadTransformer transformer,
      Notifier notifier,
      Duration maxTtl,
      Duration pollInterval,
      Duration errorAfter,
      ShutdownCoordinator shutdownCoordinator) {
    this.codecFactory = codecFactory;
    this.context =
        new AtomContext(
            atomSpi,
            transformer,
            notifier,
            maxTtl,
            AtomContext.readers(atomSpi, notifier, pollInterval, errorAfter),
            shutdownCoordinator);
  }

  @Override
  public <T> Atom<T> create(String name, Class<T> type, T initialValue, Duration ttl) {
    context.validateTtl(ttl);
    Codec<T> codec = codecFactory.create(type);
    String key = context.spi().atomKey(name);
    byte[] bytes = codec.encode(initialValue);
    String token = DefaultAtom.nextToken();
    context.spi().create(key, context.transformer().encode(bytes), token, ttl);
    context.notifier().notifyAtomChanged(key);
    return new DefaultAtom<>(context, key, codec, false);
  }

  @Override
  public <T> Atom<T> create(String name, TypeRef<T> typeRef, T initialValue, Duration ttl) {
    context.validateTtl(ttl);
    Codec<T> codec = codecFactory.create(typeRef);
    String key = context.spi().atomKey(name);
    byte[] bytes = codec.encode(initialValue);
    String token = DefaultAtom.nextToken();
    context.spi().create(key, context.transformer().encode(bytes), token, ttl);
    context.notifier().notifyAtomChanged(key);
    return new DefaultAtom<>(context, key, codec, false);
  }

  @Override
  public <T> Atom<T> connect(String name, Class<T> type) {
    Codec<T> codec = codecFactory.create(type);
    String key = context.spi().atomKey(name);
    return new DefaultAtom<>(context, key, codec, true);
  }

  @Override
  public <T> Atom<T> connect(String name, TypeRef<T> typeRef) {
    Codec<T> codec = codecFactory.create(typeRef);
    String key = context.spi().atomKey(name);
    return new DefaultAtom<>(context, key, codec, true);
  }
}
