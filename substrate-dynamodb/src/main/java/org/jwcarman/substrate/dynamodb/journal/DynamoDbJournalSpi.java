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
package org.jwcarman.substrate.dynamodb.journal;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import org.jwcarman.substrate.core.journal.AbstractJournalSpi;
import org.jwcarman.substrate.core.journal.JournalIdOrder;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.journal.JournalAlreadyExistsException;
import org.jwcarman.substrate.journal.JournalCompletedException;
import org.jwcarman.substrate.journal.JournalExpiredException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

/**
 * Keeps journals in a DynamoDB table.
 *
 * <p>An entry's ID is its number. The numbers of a journal follow one another, and an entry is
 * stored only if its number is still free. Completing and deleting a journal take a number too, so
 * everything that happens to a journal has one order. That takes one write for each append, but
 * appends to the same journal take turns.
 */
public class DynamoDbJournalSpi extends AbstractJournalSpi {

  private final JournalTable table;
  private final JournalChain chain;
  private final JournalNames names;
  private final JournalReader reader;
  private final JournalSweep sweep;
  private final JournalTableSetup setup;

  /**
   * Creates the backend.
   *
   * @param client talks to DynamoDB
   * @param prefix what the keys of journals begin with
   * @param tableName the table for all journals
   */
  public DynamoDbJournalSpi(DynamoDbClient client, String prefix, String tableName) {
    super(prefix);
    this.table = new JournalTable(client, tableName);
    this.chain = new JournalChain(table);
    this.names = new JournalNames(table, chain);
    this.reader = new JournalReader(table, chain);
    this.sweep = new JournalSweep(table, chain);
    this.setup = new JournalTableSetup(client, tableName);
  }

  /** Creates the table and its index if they aren't there, and waits until they can be used. */
  public void createTable() {
    setup.create();
  }

  /** Checks that the table is there and has the right keys and index, without creating it. */
  public void checkTable() {
    setup.check();
  }

  @Override
  public JournalRef create(String key, Duration inactivityTtl) {
    return names
        .create(key, inactivityTtl)
        .orElseThrow(() -> new JournalAlreadyExistsException(key));
  }

  @Override
  public Optional<JournalRef> find(String key) {
    return names.find(key);
  }

  @Override
  public String append(JournalRef journal, byte[] data, Duration entryTtl) {
    return chain
        .add(
            journal.token(),
            last -> last.isLive() && !last.isCompleted(),
            last -> last.thenEntry(data, entryTtl))
        .map(entry -> Long.toString(entry.number()))
        .orElseThrow(() -> whyNot(journal));
  }

  private RuntimeException whyNot(JournalRef journal) {
    return chain
            .newest(journal.token())
            .filter(last -> last.isLive() && last.isCompleted())
            .isPresent()
        ? new JournalCompletedException(journal.key())
        : new JournalExpiredException(journal.key());
  }

  @Override
  public Comparator<String> idOrder() {
    return JournalIdOrder.byNumber();
  }

  @Override
  public List<RawJournalEntry> readAfter(JournalRef journal, String afterId) {
    return raw(journal, reader.after(journal.token(), Long.parseLong(afterId)));
  }

  @Override
  public List<RawJournalEntry> readLast(JournalRef journal, int count) {
    return raw(journal, reader.last(journal.token(), count));
  }

  private static List<RawJournalEntry> raw(
      JournalRef journal, Optional<List<JournalLink>> entries) {
    return entries.orElseThrow(() -> new JournalExpiredException(journal.key())).stream()
        .map(entry ->
            new RawJournalEntry(
                Long.toString(entry.number()),
                journal.key(),
                entry.data().asByteArray(),
                Instant.ofEpochMilli(entry.time())))
        .toList();
  }

  @Override
  public void complete(JournalRef journal, Duration retentionTtl) {
    if (!retentionTtl.isZero()) {
      sweep.lookAgain(
          journal.key(),
          journal.token(),
          JournalLink.after(System.currentTimeMillis(), retentionTtl));
    }
    if (chain
        .add(journal.token(), JournalLink::isLive, last -> last.thenCompleted(retentionTtl))
        .isEmpty()) {
      throw new JournalExpiredException(journal.key());
    }
  }

  @Override
  public boolean isComplete(JournalRef journal) {
    return chain
        .newest(journal.token())
        .filter(JournalLink::isLive)
        .orElseThrow(() -> new JournalExpiredException(journal.key()))
        .isCompleted();
  }

  @Override
  public boolean delete(JournalRef journal) {
    sweep.lookAgain(journal.key(), journal.token(), System.currentTimeMillis());
    Optional<JournalLink> gone =
        chain.add(journal.token(), JournalLink::isLive, JournalLink::thenGone);
    gone.ifPresent(last ->
        table.removeLinks(
            journal.token(),
            last.number() - 1,
            System.currentTimeMillis() - JournalChain.YOUNG.toMillis()));
    return gone.isPresent();
  }

  /**
   * Removes the entries of ended journals, and what else there is of them an hour later. Counts a
   * journal each time.
   */
  @Override
  public int sweep(int maxToSweep) {
    return sweep.sweep(maxToSweep);
  }
}
