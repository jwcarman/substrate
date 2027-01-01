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
package org.jwcarman.substrate.cassandra.journal;

import com.datastax.oss.driver.api.core.CqlSession;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;
import org.jwcarman.substrate.core.journal.AbstractJournalSpi;
import org.jwcarman.substrate.core.journal.JournalIdOrder;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.journal.JournalAlreadyExistsException;
import org.jwcarman.substrate.journal.JournalCompletedException;
import org.jwcarman.substrate.journal.JournalExpiredException;

/**
 * Keeps journals in Cassandra.
 *
 * <p>A journal is one partition, with a row for its state and one for each entry. Whatever happens
 * to a journal is one lightweight transaction in that partition, which goes through only if nobody
 * else has changed the journal since. So changes of one journal take turns.
 *
 * <p>Cassandra's own TTLs remove most of what is stored. Only entries without a TTL wait for the
 * sweep.
 */
public class CassandraJournalSpi extends AbstractJournalSpi {

  private static final Duration PATIENCE = Duration.ofSeconds(10);

  private final JournalWriter writer;
  private final JournalReader reader;
  private final JournalSweep sweep;

  /**
   * Creates the backend, and its tables if asked to.
   *
   * @param session talks to Cassandra, and has a keyspace unless the table name contains one
   * @param prefix what the keys of journals begin with
   * @param tableName the table for journals; the one for cleaning up has {@code _cleanup} added
   * @param createTables whether to create the tables if they aren't there
   * @throws IllegalStateException if a table is missing or has another layout
   */
  public CassandraJournalSpi(
      CqlSession session, String prefix, String tableName, boolean createTables) {
    this(session, prefix, tableName, createTables, PATIENCE);
  }

  CassandraJournalSpi(
      CqlSession session,
      String prefix,
      String tableName,
      boolean createTables,
      Duration patience) {
    super(prefix);
    JournalTables tables = new JournalTables(session, tableName, createTables);
    this.writer = new JournalWriter(tables, patience);
    this.reader = new JournalReader(tables);
    this.sweep = new JournalSweep(tables, writer);
  }

  @Override
  public JournalRef create(String key, Duration inactivityTtl) {
    return writer
        .change(
            key,
            JournalState.NONE,
            state -> !state.isLive(),
            state -> JournalChange.to(state.thenCreated(inactivityTtl)))
        .map(created -> ref(key, created))
        .orElseThrow(() -> new JournalAlreadyExistsException(key));
  }

  private static JournalRef ref(String key, JournalState state) {
    return new JournalRef(key, Long.toString(state.start()));
  }

  /** The reference's journal. One that names none finds none. */
  private static long journal(JournalRef journal) {
    return journal.token().isEmpty() ? 0 : Long.parseLong(journal.token());
  }

  private static Predicate<JournalState> lives(JournalRef journal) {
    long start = journal(journal);
    return state -> state.isOf(start) && state.isLive();
  }

  @Override
  public Optional<JournalRef> find(String key) {
    return reader.find(key).map(state -> ref(key, state));
  }

  @Override
  public String append(JournalRef journal, byte[] data, Duration entryTtl) {
    return writer
        .change(
            journal.key(),
            lives(journal).and(state -> !state.isCompleted()),
            state -> {
              JournalState next = state.thenEntry(data.length, entryTtl);
              return new JournalChange(next, JournalEntry.of(next.last(), data, entryTtl));
            })
        .map(state -> Long.toString(state.last()))
        .orElseThrow(() -> whyNot(journal));
  }

  private RuntimeException whyNot(JournalRef journal) {
    return reader
            .live(journal.key(), journal(journal))
            .filter(JournalState::isCompleted)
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
    return raw(journal, reader.after(journal.key(), journal(journal), Long.parseLong(afterId)));
  }

  @Override
  public List<RawJournalEntry> readLast(JournalRef journal, int count) {
    return raw(journal, reader.last(journal.key(), journal(journal), count));
  }

  private static List<RawJournalEntry> raw(
      JournalRef journal, Optional<List<JournalEntry>> entries) {
    return entries.orElseThrow(() -> new JournalExpiredException(journal.key())).stream()
        .map(entry ->
            new RawJournalEntry(
                Long.toString(entry.id()),
                journal.key(),
                entry.bytes(),
                Instant.ofEpochMilli(entry.time())))
        .toList();
  }

  @Override
  public void complete(JournalRef journal, Duration retentionTtl) {
    writer
        .change(
            journal.key(),
            lives(journal),
            state -> JournalChange.to(state.thenCompleted(retentionTtl)))
        .orElseThrow(() -> new JournalExpiredException(journal.key()));
  }

  @Override
  public boolean isComplete(JournalRef journal) {
    return reader
        .live(journal.key(), journal(journal))
        .orElseThrow(() -> new JournalExpiredException(journal.key()))
        .isCompleted();
  }

  @Override
  public boolean delete(JournalRef journal) {
    return writer
        .change(journal.key(), lives(journal), state -> JournalChange.to(state.thenGone()))
        .isPresent();
  }

  /** Removes what Cassandra doesn't remove itself: entries without a TTL in ended journals. */
  @Override
  public int sweep(int maxToSweep) {
    return sweep.sweep(maxToSweep);
  }
}
