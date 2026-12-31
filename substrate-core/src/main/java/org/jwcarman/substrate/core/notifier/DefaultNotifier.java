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
package org.jwcarman.substrate.core.notifier;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jwcarman.codec.Codec;
import org.jwcarman.codec.CodecFactory;

/**
 * Default {@link Notifier}, routing every primitive's notifications over a single {@link
 * org.jwcarman.substrate.core.notifier.NotifierSpi} transport by encoding the primitive, key and
 * kind into the payload.
 */
public class DefaultNotifier implements Notifier {

  private static final Log log = LogFactory.getLog(DefaultNotifier.class);

  private final NotifierSpi spi;
  private final Codec<RawNotification> codec;
  private final ConcurrentMap<
          PrimitiveType, ConcurrentMap<String, CopyOnWriteArrayList<Consumer<Notification>>>>
      index = new ConcurrentHashMap<>();

  /**
   * Creates a notifier over the given transport.
   *
   * @param spi the transport that carries notification payloads
   * @param codecFactory supplies the codec used to encode and decode those payloads
   */
  public DefaultNotifier(NotifierSpi spi, CodecFactory codecFactory) {
    this.spi = spi;
    this.codec = codecFactory.create(RawNotification.class);
    spi.subscribe(this::onWire);
  }

  @Override
  public void notifyAtomChanged(String key) {
    publish(PrimitiveType.ATOM, key, EventType.CHANGED);
  }

  @Override
  public void notifyAtomDeleted(String key) {
    publish(PrimitiveType.ATOM, key, EventType.DELETED);
  }

  @Override
  public void notifyJournalChanged(String key) {
    publish(PrimitiveType.JOURNAL, key, EventType.CHANGED);
  }

  @Override
  public void notifyJournalCompleted(String key) {
    publish(PrimitiveType.JOURNAL, key, EventType.COMPLETED);
  }

  @Override
  public void notifyJournalDeleted(String key) {
    publish(PrimitiveType.JOURNAL, key, EventType.DELETED);
  }

  @Override
  public void notifyMailboxChanged(String key) {
    publish(PrimitiveType.MAILBOX, key, EventType.CHANGED);
  }

  @Override
  public void notifyMailboxDeleted(String key) {
    publish(PrimitiveType.MAILBOX, key, EventType.DELETED);
  }

  @Override
  public NotifierSubscription subscribeToAtom(String key, Consumer<Notification> handler) {
    return register(PrimitiveType.ATOM, key, handler);
  }

  @Override
  public NotifierSubscription subscribeToJournal(String key, Consumer<Notification> handler) {
    return register(PrimitiveType.JOURNAL, key, handler);
  }

  @Override
  public NotifierSubscription subscribeToMailbox(String key, Consumer<Notification> handler) {
    return register(PrimitiveType.MAILBOX, key, handler);
  }

  private void publish(PrimitiveType type, String key, EventType event) {
    byte[] payload = codec.encode(new RawNotification(key, type, event));
    if (type == PrimitiveType.JOURNAL) {
      spi.notifyAtOnce(payload); // what a journal stores doesn't wait for the caller's transaction
    } else {
      spi.notify(payload);
    }
  }

  private NotifierSubscription register(
      PrimitiveType type, String key, Consumer<Notification> handler) {
    var byKey = index.computeIfAbsent(type, t -> new ConcurrentHashMap<>());
    // Adding and removing both happen inside the map's per-key atomic operations, so a key dropped
    // with its last handler can never take a handler added at the same moment with it.
    byKey.compute(
        key,
        (k, existing) -> {
          var handlers =
              existing == null ? new CopyOnWriteArrayList<Consumer<Notification>>() : existing;
          handlers.add(handler);
          return handlers;
        });
    return () ->
        byKey.computeIfPresent(
            key,
            (k, handlers) -> {
              handlers.remove(handler);
              return handlers.isEmpty() ? null : handlers;
            });
  }

  private void onWire(byte[] payload) {
    RawNotification raw;
    try {
      raw = codec.decode(payload);
    } catch (RuntimeException e) {
      log.warn("Dropping malformed notification", e);
      return;
    }
    var byKey = index.get(raw.primitiveType());
    if (byKey == null) {
      return;
    }
    var handlers = byKey.get(raw.key());
    if (handlers == null) {
      return;
    }
    var typed = toTyped(raw);
    for (var h : handlers) {
      try {
        h.accept(typed);
      } catch (RuntimeException e) {
        log.warn("Notification handler threw", e);
      }
    }
  }

  private static Notification toTyped(RawNotification raw) {
    return switch (raw.eventType()) {
      case CHANGED -> new Notification.Changed(raw.key());
      case COMPLETED -> new Notification.Completed(raw.key());
      case DELETED -> new Notification.Deleted(raw.key());
    };
  }
}
