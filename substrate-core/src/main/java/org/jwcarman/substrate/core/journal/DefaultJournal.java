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
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.jwcarman.codec.Codec;
import org.jwcarman.substrate.BlockingSubscription;
import org.jwcarman.substrate.Subscriber;
import org.jwcarman.substrate.SubscriberConfig;
import org.jwcarman.substrate.Subscription;
import org.jwcarman.substrate.core.subscription.BoundedQueueHandoff;
import org.jwcarman.substrate.core.subscription.CallbackPumpSubscription;
import org.jwcarman.substrate.core.subscription.DefaultBlockingSubscription;
import org.jwcarman.substrate.core.subscription.DefaultSubscriberBuilder;
import org.jwcarman.substrate.core.ttl.TtlBounds;
import org.jwcarman.substrate.journal.Journal;
import org.jwcarman.substrate.journal.JournalEntry;
import org.jwcarman.substrate.journal.JournalNotFoundException;

/**
 * Default {@link Journal} handle: an append-only sequence at a key, read forward from a cursor and
 * closed by completing it.
 *
 * @param <T> the type of value appended to this journal
 */
public class DefaultJournal<T> implements Journal<T> {

  private final JournalContext context;
  private final String key;
  private final Codec<T> codec;
  private final AtomicBoolean connected;

  /**
   * Creates a handle on the journal stored at the given key.
   *
   * @param context the shared backend, codec and notifier wiring
   * @param key the backend storage key
   * @param codec encodes and decodes this journal's values
   * @param connected whether this handle attached to an existing journal rather than creating it
   */
  public DefaultJournal(JournalContext context, String key, Codec<T> codec, boolean connected) {
    this.context = context;
    this.key = key;
    this.codec = codec;
    this.connected = new AtomicBoolean(connected);
  }

  private void ensureExists() {
    if (connected.compareAndSet(true, false) && !context.spi().exists(key)) {
      throw new JournalNotFoundException(key);
    }
  }

  @Override
  public String append(T data, Duration ttl) {
    ensureExists();
    // Duration.ZERO is a supported entry TTL meaning "no TTL"; negatives are rejected because they
    // are destructive on several backends — see TtlBounds.
    TtlBounds.requireAtMost("Journal entry TTL", ttl, context.limits().maxEntryTtl());
    byte[] bytes = codec.encode(data);
    String entryId = context.spi().append(key, context.transformer().encode(bytes), ttl);
    context.notifier().notifyJournalChanged(key);
    return entryId;
  }

  @Override
  public void complete(Duration retentionTtl) {
    ensureExists();
    // Duration.ZERO is a supported retention TTL meaning "no TTL"; negatives are rejected because
    // they are destructive on several backends — see TtlBounds.
    TtlBounds.requireAtMost(
        "Journal retention TTL", retentionTtl, context.limits().maxRetentionTtl());
    context.spi().complete(key, retentionTtl);
    context.notifier().notifyJournalCompleted(key);
  }

  @Override
  public void delete() {
    // delete() is idempotent — no existence probe, even for connected handles
    context.spi().delete(key);
    context.notifier().notifyJournalDeleted(key);
  }

  @Override
  public BlockingSubscription<JournalEntry<T>> subscribe() {
    ensureExists();
    Optional<String> held = context.readers().newest(key);
    String startingCheckpoint = endOf(context.spi().readLast(key, 1), held);
    return buildBlockingSubscription(startingCheckpoint, List.of());
  }

  @Override
  public BlockingSubscription<JournalEntry<T>> subscribeAfter(String afterId) {
    ensureExists();
    requireWellFormed(afterId);
    return buildBlockingSubscription(afterId, List.of());
  }

  @Override
  public BlockingSubscription<JournalEntry<T>> subscribeLast(int count) {
    ensureExists();
    Optional<String> held = context.readers().newest(key);
    List<RawJournalEntry> preload = context.spi().readLast(key, count);
    String startingCheckpoint = endOf(preload, held);
    return buildBlockingSubscription(startingCheckpoint, preload);
  }

  @Override
  public Subscription subscribe(Subscriber<JournalEntry<T>> subscriber) {
    ensureExists();
    Optional<String> held = context.readers().newest(key);
    String startingCheckpoint = endOf(context.spi().readLast(key, 1), held);
    return buildCallbackSubscription(startingCheckpoint, List.of(), subscriber);
  }

  @Override
  public Subscription subscribeWith(Consumer<SubscriberConfig<JournalEntry<T>>> customizer) {
    ensureExists();
    return subscribe(DefaultSubscriberBuilder.from(customizer));
  }

  @Override
  public Subscription subscribeAfter(String afterId, Subscriber<JournalEntry<T>> subscriber) {
    ensureExists();
    requireWellFormed(afterId);
    return buildCallbackSubscription(afterId, List.of(), subscriber);
  }

  @Override
  public Subscription subscribeAfterWith(
      String afterId, Consumer<SubscriberConfig<JournalEntry<T>>> customizer) {
    ensureExists();
    return subscribeAfter(afterId, DefaultSubscriberBuilder.from(customizer));
  }

  @Override
  public Subscription subscribeLast(int count, Subscriber<JournalEntry<T>> subscriber) {
    ensureExists();
    Optional<String> held = context.readers().newest(key);
    List<RawJournalEntry> preload = context.spi().readLast(key, count);
    String startingCheckpoint = endOf(preload, held);
    return buildCallbackSubscription(startingCheckpoint, preload, subscriber);
  }

  @Override
  public Subscription subscribeLastWith(
      int count, Consumer<SubscriberConfig<JournalEntry<T>>> customizer) {
    ensureExists();
    return subscribeLast(count, DefaultSubscriberBuilder.from(customizer));
  }

  @Override
  public String key() {
    return key;
  }

  private BlockingSubscription<JournalEntry<T>> buildBlockingSubscription(
      String startingCheckpoint, List<RawJournalEntry> preload) {
    BoundedQueueHandoff<JournalEntry<T>> handoff =
        new BoundedQueueHandoff<>(context.limits().subscriptionQueueCapacity());
    Runnable canceller = follow(handoff, startingCheckpoint, preload);
    return new DefaultBlockingSubscription<>(handoff, canceller, context.shutdownCoordinator());
  }

  private Subscription buildCallbackSubscription(
      String startingCheckpoint,
      List<RawJournalEntry> preload,
      Subscriber<JournalEntry<T>> subscriber) {
    BoundedQueueHandoff<JournalEntry<T>> handoff =
        new BoundedQueueHandoff<>(context.limits().subscriptionQueueCapacity());
    Runnable canceller = follow(handoff, startingCheckpoint, preload);
    var source =
        new DefaultBlockingSubscription<>(handoff, canceller, context.shutdownCoordinator());
    return new CallbackPumpSubscription<>(source, subscriber);
  }

  private Runnable follow(
      BoundedQueueHandoff<JournalEntry<T>> handoff,
      String startingCheckpoint,
      List<RawJournalEntry> preload) {
    return JournalFollower.start(
        key, context.spi(), context.readers(), handoff, this::decode, startingCheckpoint, preload);
  }

  /**
   * Returns the ID of the last entry so far, or {@code null} if there is none. The shared reader
   * may hold entries that have expired since, which the backend no longer returns; they are from
   * before the subscription too, and must not be delivered as new.
   *
   * @param last the last entries that the backend returns
   * @param held the newest entry that the shared reader held before {@code last} was read
   */
  private String endOf(List<RawJournalEntry> last, Optional<String> held) {
    String stored = last.isEmpty() ? null : last.getLast().id();
    Optional<Comparator<String>> order = context.spi().idOrder();
    if (held.isEmpty() || order.isEmpty()) {
      return stored;
    }
    return stored == null || order.get().compare(held.get(), stored) > 0 ? held.get() : stored;
  }

  /** Refuses an ID in another backend's format now, rather than when the entries are read. */
  private void requireWellFormed(String afterId) {
    if (afterId != null) {
      context.spi().idOrder().ifPresent(order -> order.compare(afterId, afterId));
    }
  }

  private JournalEntry<T> decode(RawJournalEntry raw) {
    return new JournalEntry<>(
        raw.id(),
        raw.key(),
        codec.decode(context.transformer().decode(raw.data())),
        raw.timestamp());
  }
}
