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
import java.util.concurrent.atomic.AtomicBoolean;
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
import org.jwcarman.substrate.core.subscription.FeederSupport;
import org.jwcarman.substrate.core.subscription.FeederSupport.StepResult;
import org.jwcarman.substrate.core.ttl.TtlBounds;
import org.jwcarman.substrate.journal.Journal;
import org.jwcarman.substrate.journal.JournalEntry;
import org.jwcarman.substrate.journal.JournalExpiredException;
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
    List<RawJournalEntry> lastEntries = context.spi().readLast(key, 1);
    String startingCheckpoint = lastEntries.isEmpty() ? null : lastEntries.getLast().id();
    return buildBlockingSubscription(startingCheckpoint, List.of());
  }

  @Override
  public BlockingSubscription<JournalEntry<T>> subscribeAfter(String afterId) {
    ensureExists();
    return buildBlockingSubscription(afterId, List.of());
  }

  @Override
  public BlockingSubscription<JournalEntry<T>> subscribeLast(int count) {
    ensureExists();
    List<RawJournalEntry> preload = context.spi().readLast(key, count);
    String startingCheckpoint = preload.isEmpty() ? null : preload.getLast().id();
    return buildBlockingSubscription(startingCheckpoint, preload);
  }

  @Override
  public Subscription subscribe(Subscriber<JournalEntry<T>> subscriber) {
    ensureExists();
    List<RawJournalEntry> lastEntries = context.spi().readLast(key, 1);
    String startingCheckpoint = lastEntries.isEmpty() ? null : lastEntries.getLast().id();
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
    List<RawJournalEntry> preload = context.spi().readLast(key, count);
    String startingCheckpoint = preload.isEmpty() ? null : preload.getLast().id();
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
    Runnable canceller = startFeeder(handoff, startingCheckpoint, preload);
    return new DefaultBlockingSubscription<>(handoff, canceller, context.shutdownCoordinator());
  }

  private Subscription buildCallbackSubscription(
      String startingCheckpoint,
      List<RawJournalEntry> preload,
      Subscriber<JournalEntry<T>> subscriber) {
    BoundedQueueHandoff<JournalEntry<T>> handoff =
        new BoundedQueueHandoff<>(context.limits().subscriptionQueueCapacity());
    Runnable canceller = startFeeder(handoff, startingCheckpoint, preload);
    var source =
        new DefaultBlockingSubscription<>(handoff, canceller, context.shutdownCoordinator());
    return new CallbackPumpSubscription<>(source, subscriber);
  }

  private Runnable startFeeder(
      BoundedQueueHandoff<JournalEntry<T>> handoff,
      String startingCheckpoint,
      List<RawJournalEntry> preload) {
    AtomicReference<String> checkpoint = new AtomicReference<>(startingCheckpoint);
    AtomicBoolean preloaded = new AtomicBoolean(false);

    return FeederSupport.start(
        key,
        context.notifier()::subscribeToJournal,
        handoff,
        "substrate-journal-feeder",
        context.pollInterval(),
        () -> runOneIteration(handoff, checkpoint, preloaded, preload));
  }

  private StepResult runOneIteration(
      BoundedQueueHandoff<JournalEntry<T>> handoff,
      AtomicReference<String> checkpoint,
      AtomicBoolean preloaded,
      List<RawJournalEntry> preload) {
    pushPreloadIfNeeded(handoff, checkpoint, preloaded, preload);
    try {
      // A backend may return only part of what there is. More than one entry means this subscriber
      // is behind, so read on at once; a single entry is the usual case for one that has caught up,
      // and is not worth a second read.
      while (readBatchAndPush(handoff, checkpoint) > 1 && !handoff.isTerminated()) {
        // keep reading
      }
      if (!context.spi().isComplete(key)) {
        return StepResult.CONTINUE;
      }
      // Nothing can be appended any more, so the first empty read is the end of the journal.
      while (readBatchAndPush(handoff, checkpoint) > 0 && !handoff.isTerminated()) {
        // keep reading
      }
      handoff.markCompleted();
      return StepResult.DONE;
    } catch (JournalExpiredException _) {
      return StepResult.GONE;
    }
  }

  private void pushPreloadIfNeeded(
      BoundedQueueHandoff<JournalEntry<T>> handoff,
      AtomicReference<String> checkpoint,
      AtomicBoolean preloaded,
      List<RawJournalEntry> preload) {
    if (!preloaded.compareAndSet(false, true)) {
      return;
    }
    for (RawJournalEntry raw : preload) {
      handoff.deliver(decode(raw));
      checkpoint.set(raw.id());
    }
  }

  private int readBatchAndPush(
      BoundedQueueHandoff<JournalEntry<T>> handoff, AtomicReference<String> checkpoint) {
    List<RawJournalEntry> batch = readAfterCheckpoint(checkpoint.get());
    for (RawJournalEntry raw : batch) {
      handoff.deliver(decode(raw));
      checkpoint.set(raw.id());
    }
    return batch.size();
  }

  private List<RawJournalEntry> readAfterCheckpoint(String cp) {
    if (cp != null) {
      return context.spi().readAfter(key, cp);
    }
    return context.spi().readLast(key, Integer.MAX_VALUE);
  }

  private JournalEntry<T> decode(RawJournalEntry raw) {
    return new JournalEntry<>(
        raw.id(),
        raw.key(),
        codec.decode(context.transformer().decode(raw.data())),
        raw.timestamp());
  }
}
