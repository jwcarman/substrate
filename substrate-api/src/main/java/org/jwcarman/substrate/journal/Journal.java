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
package org.jwcarman.substrate.journal;

import java.time.Duration;
import java.util.function.Consumer;
import org.jwcarman.substrate.BlockingSubscription;
import org.jwcarman.substrate.Subscriber;
import org.jwcarman.substrate.SubscriberConfig;
import org.jwcarman.substrate.Subscription;

/**
 * A distributed append-only event stream with per-entry TTLs, a completion lifecycle, and monotonic
 * ordering.
 *
 * <p>Each journal is identified by a unique key and supports multiple concurrent producers and
 * consumers. Entries are appended with individual time-to-live durations and are assigned
 * monotonically increasing IDs that can be used as resume checkpoints.
 *
 * <p><strong>Inactivity TTL.</strong> A journal is created with an inactivity TTL (see {@link
 * JournalFactory#create(String, Class, Duration)}). If no entries are appended within that duration
 * the journal auto-expires and subsequent operations throw {@link JournalExpiredException}. Each
 * successful {@code append} resets the inactivity timer.
 *
 * <p><strong>Completion and retention.</strong> Calling {@link #complete(Duration)} marks the
 * journal as completed. No further appends are accepted (they throw {@link
 * JournalCompletedException}), but existing entries remain readable for the specified retention
 * period. Once the retention TTL elapses the journal expires fully.
 *
 * <p><strong>One journal, not its name.</strong> A handle belongs to the journal it was created for
 * or first found. Once that journal has expired or been deleted, the handle's operations throw
 * {@link JournalExpiredException} and its subscriptions end, even if the name has been used again
 * since.
 *
 * <p><strong>Transactions.</strong> What is written to a journal doesn't depend on a transaction of
 * the caller. An entry stays if that transaction rolls back.
 *
 * <p>Backends differ in how much of this they keep; the documentation of each says so.
 *
 * <p>All methods are thread-safe.
 *
 * <h2>Usage example</h2>
 *
 * <pre>{@code
 * // Producer
 * Journal<String> journal = factory.create("events", String.class, Duration.ofMinutes(30));
 * journal.append("event-1", Duration.ofHours(1));
 * journal.append("event-2", Duration.ofHours(1));
 * journal.complete(Duration.ofMinutes(5));
 *
 * // Consumer
 * BlockingSubscription<JournalEntry<String>> sub = journal.subscribe();
 * while (sub.isActive()) {
 *     NextResult<JournalEntry<String>> result = sub.next(Duration.ofSeconds(5));
 *     switch (result) {
 *         case NextResult.Value<JournalEntry<String>> v -> process(v.value());
 *         case NextResult.Timeout<?> t -> { /* poll again *​/ }
 *         case NextResult.Completed<?> c -> log.info("journal completed");
 *         case NextResult.Expired<?> e -> log.warn("journal expired");
 *         case NextResult.Deleted<?> d -> log.warn("journal deleted");
 *         case NextResult.Errored<?> err -> log.error("error", err.cause());
 *     }
 * }
 * }</pre>
 *
 * @param <T> the entry payload type
 * @see JournalFactory
 * @see JournalEntry
 * @see BlockingSubscription
 */
public interface Journal<T> {

  /**
   * Appends an entry to this journal with the given time-to-live.
   *
   * <p>Each successful append resets the journal's inactivity timer.
   *
   * <p>The entry TTL is a per-record retention hint rather than a lease, so {@code Duration.ZERO}
   * is legal and means "store this entry without a TTL". Backends that manage retention at the
   * stream level rather than per entry ignore the value entirely.
   *
   * @param data the entry payload
   * @param ttl time-to-live for this individual entry, or {@code Duration.ZERO} for no TTL
   * @return the generated entry ID, monotonically ordered with respect to other entries in this
   *     journal
   * @throws JournalCompletedException if this journal has already been completed
   * @throws JournalExpiredException if this journal has expired or been deleted
   * @throws IllegalArgumentException if {@code ttl} is negative or exceeds the maximum allowed
   *     entry TTL
   */
  String append(T data, Duration ttl);

  /**
   * Marks this journal as completed with the given retention TTL.
   *
   * <p>After completion no further entries may be appended. Existing entries and active
   * subscriptions remain readable until the retention period elapses, at which point the journal
   * expires fully.
   *
   * <p>Like the entry TTL, the retention TTL is a retention hint rather than a lease: {@code
   * Duration.ZERO} is legal and means "retain without a TTL".
   *
   * <p>Completing a journal again replaces its retention TTL, which counts from that call.
   *
   * @param retentionTtl how long the journal remains readable after completion, or {@code
   *     Duration.ZERO} for no TTL
   * @throws JournalExpiredException if this journal has expired or been deleted
   * @throws IllegalArgumentException if {@code retentionTtl} is negative or exceeds the maximum
   *     allowed retention TTL
   */
  void complete(Duration retentionTtl);

  /**
   * Explicitly deletes this journal and all of its entries.
   *
   * <p>Active subscriptions receive a {@link org.jwcarman.substrate.NextResult.Deleted} result.
   * Deleting a journal that is gone does nothing, also when its name has been used again.
   */
  void delete();

  /**
   * Subscribe from the current tail. Only entries appended after this call are delivered.
   * Historical entries (those already in the journal when {@code subscribe} is called) are NOT
   * replayed.
   *
   * @return a blocking subscription that delivers future entries
   */
  BlockingSubscription<JournalEntry<T>> subscribe();

  /**
   * Subscribe starting strictly after {@code afterId}. All entries with an id greater than {@code
   * afterId} are delivered, followed by new entries as they arrive. Useful for resuming from a
   * persisted checkpoint.
   *
   * @param afterId the entry ID to resume after (exclusive)
   * @return a blocking subscription starting after the given entry
   * @throws IllegalArgumentException if the ID isn't in the backend's format
   */
  BlockingSubscription<JournalEntry<T>> subscribeAfter(String afterId);

  /**
   * Subscribe starting with the last {@code count} retained entries, then continue with new entries
   * as they arrive. Useful for "show the last N events, then tail" patterns.
   *
   * @param count the number of recent entries to replay before tailing
   * @return a blocking subscription starting from the last {@code count} entries
   */
  BlockingSubscription<JournalEntry<T>> subscribeLast(int count);

  /**
   * Callback subscribe from current tail with a ready-made {@link Subscriber}.
   *
   * @param subscriber the subscriber to deliver journal entries to
   * @return a cancellable subscription handle
   */
  Subscription subscribe(Subscriber<JournalEntry<T>> subscriber);

  /**
   * Callback subscribe from current tail with a {@link SubscriberConfig} customizer.
   *
   * @param customizer lambda that configures the subscriber's handlers
   * @return a cancellable subscription handle
   */
  Subscription subscribeWith(Consumer<SubscriberConfig<JournalEntry<T>>> customizer);

  /**
   * Callback subscribe from a checkpoint with a ready-made {@link Subscriber}.
   *
   * @param afterId the entry ID to resume after (exclusive)
   * @param subscriber the subscriber to deliver journal entries to
   * @return a cancellable subscription handle
   * @throws IllegalArgumentException if the ID isn't in the backend's format
   */
  Subscription subscribeAfter(String afterId, Subscriber<JournalEntry<T>> subscriber);

  /**
   * Callback subscribe from a checkpoint with a {@link SubscriberConfig} customizer.
   *
   * @param afterId the entry ID to resume after (exclusive)
   * @param customizer lambda that configures the subscriber's handlers
   * @return a cancellable subscription handle
   * @throws IllegalArgumentException if the ID isn't in the backend's format
   */
  Subscription subscribeAfterWith(
      String afterId, Consumer<SubscriberConfig<JournalEntry<T>>> customizer);

  /**
   * Callback subscribe from last N entries with a ready-made {@link Subscriber}.
   *
   * @param count the number of recent entries to replay before tailing
   * @param subscriber the subscriber to deliver journal entries to
   * @return a cancellable subscription handle
   */
  Subscription subscribeLast(int count, Subscriber<JournalEntry<T>> subscriber);

  /**
   * Callback subscribe from last N entries with a {@link SubscriberConfig} customizer.
   *
   * @param count the number of recent entries to replay before tailing
   * @param customizer lambda that configures the subscriber's handlers
   * @return a cancellable subscription handle
   */
  Subscription subscribeLastWith(int count, Consumer<SubscriberConfig<JournalEntry<T>>> customizer);

  /**
   * Returns the backend key that uniquely identifies this journal.
   *
   * @return the journal key
   */
  String key();
}
