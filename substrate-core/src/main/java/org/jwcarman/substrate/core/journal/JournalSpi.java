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
import org.jwcarman.substrate.core.sweep.Sweepable;
import org.jwcarman.substrate.journal.JournalAlreadyExistsException;
import org.jwcarman.substrate.journal.JournalCompletedException;
import org.jwcarman.substrate.journal.JournalExpiredException;

/**
 * What a backend does to store journals. It owns no threads and no callbacks: it stores bytes, and
 * throws when it can't.
 *
 * <p>Every journal keeps these rules, whichever nodes and threads use it:
 *
 * <ol>
 *   <li><strong>Create.</strong> Of several creators of one name, one gets it. The others get
 *       {@link JournalAlreadyExistsException}. A name is free again once its journal has expired or
 *       been deleted, whether or not it has been swept.
 *   <li><strong>Inactivity.</strong> A journal that isn't completed expires when nothing has been
 *       appended for its inactivity TTL. Every append starts the time again, and nothing else does.
 *   <li><strong>Entry TTL.</strong> An entry isn't read once its own TTL has run out. {@code
 *       Duration.ZERO} means that it has none.
 *   <li><strong>Complete.</strong> A completed journal takes no more entries, and can be read for
 *       its retention TTL. Completing it again replaces that TTL, counted from the later call.
 *   <li><strong>Append and complete.</strong> They take turns: an append either is part of the
 *       completed journal, or throws {@link JournalCompletedException}.
 *   <li><strong>Gone.</strong> Every operation on a journal that has expired, been deleted or been
 *       swept throws {@link JournalExpiredException}, except {@link #delete}, which does nothing.
 *       That is so even if another journal has the name by then: a {@link JournalRef} never reaches
 *       a journal other than its own.
 *   <li><strong>Order.</strong> Entries become visible in the order of their IDs. A reader that has
 *       seen an entry has seen, or can still read, all those before it, and none appears there
 *       later.
 *   <li><strong>IDs.</strong> An ID is greater than all those before it in the journal, and than
 *       those of earlier journals with its name.
 *   <li><strong>Failures.</strong> An operation that fails throws. It never answers with nothing
 *       instead.
 *   <li><strong>No other limits.</strong> No setting for the store as a whole ends a journal or
 *       removes its entries early, apart from a documented greatest length.
 *   <li><strong>Transactions.</strong> What is written doesn't depend on a transaction of the
 *       caller. It is there when the call returns, and stays.
 * </ol>
 *
 * <p>{@code JournalSpiContract} in {@code substrate-contract-tests} checks them. PostgreSQL, Redis,
 * NATS, Hazelcast, MongoDB and the in-memory backend keep them all. The other backends don't yet;
 * the documentation of journals says where they differ.
 */
public interface JournalSpi extends Sweepable {

  /**
   * Create a new journal with an inactivity TTL. Must be atomic set-if-not-exists.
   *
   * @param key the backend storage key for the journal
   * @param inactivityTtl how long the journal may go without an append before it expires
   * @return refers to the new journal, and to no other that has had or will have this key
   * @throws JournalAlreadyExistsException if a live journal already exists at this key
   */
  JournalRef create(String key, Duration inactivityTtl);

  /**
   * Finds the live journal at a key.
   *
   * <p>A journal is "live" if it was created and has not expired. Completed journals within their
   * retention window are live too: they can be attached to and read, even though they no longer
   * accept appends.
   *
   * @param key the backend storage key
   * @return refers to the journal, or empty if there is no live one
   */
  Optional<JournalRef> find(String key);

  /**
   * Append an entry, resetting the journal's inactivity timer atomically.
   *
   * @param journal the journal
   * @param data the encoded entry payload
   * @param entryTtl how long this entry remains readable; {@code Duration.ZERO} stores it without a
   *     TTL
   * @return the id of the appended entry, ordered after every id already in the journal
   * @throws JournalCompletedException if the journal is completed
   * @throws JournalExpiredException if the journal is gone
   */
  String append(JournalRef journal, byte[] data, Duration entryTtl);

  /**
   * Read entries strictly after the given id, oldest first. An implementation may return only the
   * first part of a long run of entries, and callers read again from the last id they were given;
   * it must return at least one entry whenever there is one.
   *
   * @param journal the journal
   * @param afterId the exclusive lower bound cursor
   * @return the entries after the cursor in append order, empty if there are none
   * @throws JournalExpiredException if the journal is gone
   */
  List<RawJournalEntry> readAfter(JournalRef journal, String afterId);

  /**
   * Read the last {@code count} entries in chronological order.
   *
   * @param journal the journal
   * @param count the maximum number of entries to return
   * @return up to {@code count} of the most recent entries, oldest first
   * @throws JournalExpiredException if the journal is gone
   */
  List<RawJournalEntry> readLast(JournalRef journal, int count);

  /**
   * Mark the journal as completed with a retention TTL. Calling on an already-completed journal
   * updates the retention TTL (latest call wins).
   *
   * @param journal the journal
   * @param retentionTtl how long the completed journal stays readable; {@code Duration.ZERO}
   *     retains it without a TTL
   * @throws JournalExpiredException if the journal is gone
   */
  void complete(JournalRef journal, Duration retentionTtl);

  /**
   * Removes the journal and all of its entries. This operation is idempotent — deleting a journal
   * that is gone is a no-op.
   *
   * @param journal the journal
   * @return whether this call removed it; a backend that can't tell returns {@code true}
   */
  boolean delete(JournalRef journal);

  /**
   * Returns whether the journal has been marked as completed.
   *
   * @param journal the journal
   * @return {@code true} if the journal has been completed; {@code false} otherwise
   * @throws JournalExpiredException if the journal is gone
   */
  boolean isComplete(JournalRef journal);

  /**
   * Builds a backend storage key from a logical journal name.
   *
   * @param name the logical journal name
   * @return the fully-qualified backend key
   */
  String journalKey(String name);

  /**
   * Returns the order of this backend's entry IDs: exactly the order in which {@link #readAfter}
   * returns them. With it, subscribers whose positions differ can share what is read for one of
   * them. Its {@code compare} throws {@link IllegalArgumentException} for an ID that is not in this
   * backend's format, so that a malformed ID is refused when a subscription is opened.
   *
   * @return the order
   */
  Comparator<String> idOrder();
}
