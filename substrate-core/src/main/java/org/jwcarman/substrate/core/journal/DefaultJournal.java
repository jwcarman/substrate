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
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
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

  /** The journal, or {@code null} as long as a connected handle hasn't found one. */
  private final AtomicReference<JournalRef> found;

  /**
   * Creates a handle on a journal.
   *
   * @param context the shared backend, codec and notifier wiring
   * @param journal the journal
   * @param codec encodes and decodes this journal's values
   */
  public DefaultJournal(JournalContext context, JournalRef journal, Codec<T> codec) {
    this(context, journal.key(), journal, codec);
  }

  /**
   * Creates a handle on the journal that the first operation finds at the given key. From then on
   * it belongs to that journal, and not to a later one at the same key.
   *
   * @param context the shared backend, codec and notifier wiring
   * @param key the backend storage key
   * @param codec encodes and decodes this journal's values
   */
  public DefaultJournal(JournalContext context, String key, Codec<T> codec) {
    this(context, key, null, codec);
  }

  private DefaultJournal(JournalContext context, String key, JournalRef journal, Codec<T> codec) {
    this.context = context;
    this.key = key;
    this.codec = codec;
    this.found = new AtomicReference<>(journal);
  }

  private JournalRef journal() {
    return find().orElseThrow(() -> new JournalNotFoundException(key));
  }

  private Optional<JournalRef> find() {
    if (found.get() == null) {
      context.spi().find(key).ifPresent(journal -> found.compareAndSet(null, journal));
    }
    return Optional.ofNullable(found.get());
  }

  @Override
  public String append(T data, Duration ttl) {
    JournalRef journal = journal();
    // Duration.ZERO is a supported entry TTL meaning "no TTL"; negatives are rejected because they
    // are destructive on several backends — see TtlBounds.
    TtlBounds.requireAtMost("Journal entry TTL", ttl, context.limits().maxEntryTtl());
    byte[] bytes = codec.encode(data);
    String entryId = context.spi().append(journal, context.transformer().encode(bytes), ttl);
    context.notifier().notifyJournalChanged(journal.channel());
    return entryId;
  }

  @Override
  public void complete(Duration retentionTtl) {
    JournalRef journal = journal();
    // Duration.ZERO is a supported retention TTL meaning "no TTL"; negatives are rejected because
    // they are destructive on several backends — see TtlBounds.
    TtlBounds.requireAtMost(
        "Journal retention TTL", retentionTtl, context.limits().maxRetentionTtl());
    context.spi().complete(journal, retentionTtl);
    context.notifier().notifyJournalCompleted(journal.channel());
  }

  @Override
  public void delete() {
    // delete() is idempotent, so a handle that finds no journal doesn't throw. A backend that can't
    // tell journals apart may not find one that is still empty, but can delete it all the same.
    JournalRef journal = find().orElseGet(() -> JournalRef.untold(key));
    if (context.spi().delete(journal)) {
      context.notifier().notifyJournalDeleted(journal.channel());
    }
  }

  @Override
  public BlockingSubscription<JournalEntry<T>> subscribe() {
    JournalRef journal = journal();
    Optional<String> held = context.readers().newest(journal);
    String startingCheckpoint = endOf(context.spi().readLast(journal, 1), held);
    return buildBlockingSubscription(journal, startingCheckpoint, List.of());
  }

  @Override
  public BlockingSubscription<JournalEntry<T>> subscribeAfter(String afterId) {
    JournalRef journal = journal();
    requireWellFormed(afterId);
    return buildBlockingSubscription(journal, afterId, List.of());
  }

  @Override
  public BlockingSubscription<JournalEntry<T>> subscribeLast(int count) {
    JournalRef journal = journal();
    Optional<String> held = context.readers().newest(journal);
    List<RawJournalEntry> preload = context.spi().readLast(journal, count);
    String startingCheckpoint = endOf(preload, held);
    return buildBlockingSubscription(journal, startingCheckpoint, preload);
  }

  @Override
  public Subscription subscribe(Subscriber<JournalEntry<T>> subscriber) {
    JournalRef journal = journal();
    Optional<String> held = context.readers().newest(journal);
    String startingCheckpoint = endOf(context.spi().readLast(journal, 1), held);
    return buildCallbackSubscription(journal, startingCheckpoint, List.of(), subscriber);
  }

  @Override
  public Subscription subscribeWith(Consumer<SubscriberConfig<JournalEntry<T>>> customizer) {
    return subscribe(DefaultSubscriberBuilder.from(customizer));
  }

  @Override
  public Subscription subscribeAfter(String afterId, Subscriber<JournalEntry<T>> subscriber) {
    JournalRef journal = journal();
    requireWellFormed(afterId);
    return buildCallbackSubscription(journal, afterId, List.of(), subscriber);
  }

  @Override
  public Subscription subscribeAfterWith(
      String afterId, Consumer<SubscriberConfig<JournalEntry<T>>> customizer) {
    return subscribeAfter(afterId, DefaultSubscriberBuilder.from(customizer));
  }

  @Override
  public Subscription subscribeLast(int count, Subscriber<JournalEntry<T>> subscriber) {
    JournalRef journal = journal();
    Optional<String> held = context.readers().newest(journal);
    List<RawJournalEntry> preload = context.spi().readLast(journal, count);
    String startingCheckpoint = endOf(preload, held);
    return buildCallbackSubscription(journal, startingCheckpoint, preload, subscriber);
  }

  @Override
  public Subscription subscribeLastWith(
      int count, Consumer<SubscriberConfig<JournalEntry<T>>> customizer) {
    return subscribeLast(count, DefaultSubscriberBuilder.from(customizer));
  }

  @Override
  public String key() {
    return key;
  }

  private BlockingSubscription<JournalEntry<T>> buildBlockingSubscription(
      JournalRef journal, String startingCheckpoint, List<RawJournalEntry> preload) {
    BoundedQueueHandoff<JournalEntry<T>> handoff =
        new BoundedQueueHandoff<>(context.limits().subscriptionQueueCapacity());
    Runnable canceller = follow(journal, handoff, startingCheckpoint, preload);
    return new DefaultBlockingSubscription<>(handoff, canceller, context.shutdownCoordinator());
  }

  private Subscription buildCallbackSubscription(
      JournalRef journal,
      String startingCheckpoint,
      List<RawJournalEntry> preload,
      Subscriber<JournalEntry<T>> subscriber) {
    BoundedQueueHandoff<JournalEntry<T>> handoff =
        new BoundedQueueHandoff<>(context.limits().subscriptionQueueCapacity());
    Runnable canceller = follow(journal, handoff, startingCheckpoint, preload);
    var source =
        new DefaultBlockingSubscription<>(handoff, canceller, context.shutdownCoordinator());
    return new CallbackPumpSubscription<>(source, subscriber);
  }

  private Runnable follow(
      JournalRef journal,
      BoundedQueueHandoff<JournalEntry<T>> handoff,
      String startingCheckpoint,
      List<RawJournalEntry> preload) {
    return JournalFollower.start(
        journal,
        context.spi(),
        context.readers(),
        handoff,
        this::decode,
        startingCheckpoint,
        preload);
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
    if (held.isEmpty()) {
      return stored;
    }
    boolean heldIsNewer = stored == null || context.spi().idOrder().compare(held.get(), stored) > 0;
    return heldIsNewer ? held.get() : stored;
  }

  /** Refuses an ID in another backend's format now, rather than when the entries are read. */
  private void requireWellFormed(String afterId) {
    if (afterId != null) {
      context.spi().idOrder().compare(afterId, afterId);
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
