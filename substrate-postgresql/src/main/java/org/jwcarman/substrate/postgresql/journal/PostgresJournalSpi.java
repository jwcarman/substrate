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
package org.jwcarman.substrate.postgresql.journal;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.jwcarman.substrate.core.journal.AbstractJournalSpi;
import org.jwcarman.substrate.core.journal.JournalIdOrder;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.journal.JournalAlreadyExistsException;
import org.jwcarman.substrate.journal.JournalCompletedException;
import org.jwcarman.substrate.journal.JournalExpiredException;
import org.jwcarman.substrate.postgresql.OwnTransactions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * PostgreSQL-backed {@link org.jwcarman.substrate.core.journal.JournalSpi}.
 *
 * <p>PostgreSQL has no native record expiry, so both of a journal's clocks are kept as explicit
 * deadline columns and reclaimed by {@link #sweep(int)}:
 *
 * <ul>
 *   <li>the journal's own lease lives in {@code substrate_journal.dies_at} — the inactivity
 *       deadline while the journal is active, pushed forward by every {@link #append append}, and
 *       the retention deadline once {@link #complete complete} is called;
 *   <li>each entry's lease lives in {@code substrate_journal_entries.expires_at}.
 * </ul>
 *
 * <p>A {@code NULL} deadline means "no TTL", which {@code Duration.ZERO} asks for. Past-deadline
 * rows stop being visible immediately, because every read is gated on the deadline, and are
 * physically removed by the next sweep. A stopped sweeper therefore delays reclamation but never
 * resurrects expired data. All deadlines go by the database's clock.
 *
 * <p>Whoever changes a journal, other than to trim it or to remove expired entries, locks its row
 * in {@code substrate_journal} first, and holds the lock until the change is committed. An append
 * takes its entry's ID while it has the lock, so the entries of a journal become visible in the
 * order of their IDs. Every operation has a connection and a transaction of its own; see {@link
 * OwnTransactions}.
 */
public class PostgresJournalSpi extends AbstractJournalSpi {

  private static final Logger log = LoggerFactory.getLogger(PostgresJournalSpi.class);

  private static final int TRIM_INTERVAL = 100;

  /** How many entries one {@link #readAfter} returns at most. */
  private static final int MAX_READ = 1000;

  /**
   * Restricts a statement to one journal, as long as it is live. The time is looked at when the row
   * is, rather than when the statement began: it may have waited for the row's lock.
   */
  private static final String THE_LIVE_JOURNAL =
      " key = ? AND token = ? AND (dies_at IS NULL OR dies_at > clock_timestamp())";

  /** Now and a number of milliseconds that may be {@code NULL}, for no deadline at all. */
  private static final String DEADLINE =
      "clock_timestamp() + CAST(? AS BIGINT) * INTERVAL '1 millisecond'";

  private static final String CREATE =
      "INSERT INTO substrate_journal (key, token, inactivity_ttl_millis, dies_at, completed)"
          + " VALUES (?, ?, ?, "
          + DEADLINE
          + ", FALSE)"
          + " ON CONFLICT (key) DO UPDATE SET"
          + " token = EXCLUDED.token,"
          + " inactivity_ttl_millis = EXCLUDED.inactivity_ttl_millis,"
          + " dies_at = EXCLUDED.dies_at,"
          + " completed = FALSE"
          + " WHERE substrate_journal.dies_at <= clock_timestamp()";

  /** One statement, and so one transaction: the entry's ID is taken once the row is locked. */
  private static final String APPEND =
      "WITH journal AS (UPDATE substrate_journal SET dies_at = CASE"
          + " WHEN inactivity_ttl_millis > 0"
          + " THEN clock_timestamp() + inactivity_ttl_millis * INTERVAL '1 millisecond' END"
          + " WHERE NOT completed AND"
          + THE_LIVE_JOURNAL
          + " RETURNING key)"
          + " INSERT INTO substrate_journal_entries (key, data, timestamp, expires_at)"
          + " SELECT key, ?, clock_timestamp(), "
          + DEADLINE
          + " FROM journal RETURNING id";

  private static final String COMPLETE =
      "UPDATE substrate_journal SET completed = TRUE, dies_at = "
          + DEADLINE
          + " WHERE"
          + THE_LIVE_JOURNAL;

  /**
   * The journal and its entries in one statement, so that they belong together: no row means that
   * the journal is gone, and a row without an ID that it has no such entries.
   */
  private static final String READ =
      "SELECT entry.id, entry.data, entry.timestamp"
          + " FROM (SELECT key FROM substrate_journal WHERE"
          + THE_LIVE_JOURNAL
          + ") journal LEFT JOIN LATERAL ("
          + "SELECT id, data, timestamp FROM substrate_journal_entries"
          + " WHERE key = journal.key AND (expires_at IS NULL OR expires_at > NOW())";

  private static final String READ_AFTER =
      READ + " AND id > ? ORDER BY id LIMIT ?) entry ON TRUE ORDER BY entry.id";

  private static final String READ_LAST =
      READ + " ORDER BY id DESC LIMIT ?) entry ON TRUE ORDER BY entry.id";

  /**
   * SKIP LOCKED lets sweepers on several nodes take different batches without waiting for each
   * other. ARRAY(...) runs the subquery exactly once; with IN, some query plans run it again for
   * every row, and the limit no longer holds.
   */
  private static final String SWEEP_JOURNALS =
      "DELETE FROM substrate_journal WHERE ctid = ANY (ARRAY("
          + " SELECT ctid FROM substrate_journal"
          + " WHERE dies_at <= NOW()"
          + " ORDER BY dies_at"
          + " LIMIT ?"
          + " FOR UPDATE SKIP LOCKED"
          + ")) RETURNING key";

  private static final String SWEEP_ENTRIES =
      "DELETE FROM substrate_journal_entries WHERE ctid = ANY (ARRAY("
          + " SELECT ctid FROM substrate_journal_entries"
          + " WHERE expires_at <= NOW()"
          + " ORDER BY expires_at"
          + " LIMIT ?"
          + " FOR UPDATE SKIP LOCKED"
          + "))";

  /** Removes every entry belonging to one journal. */
  private static final String DELETE_ENTRIES_FOR_KEY =
      "DELETE FROM substrate_journal_entries WHERE key = ?";

  private final OwnTransactions transactions;
  private final long maxLen;
  private final AtomicLong appendCounter = new AtomicLong(0);

  public PostgresJournalSpi(JdbcTemplate jdbcTemplate, String prefix, long maxLen) {
    super(prefix);
    this.transactions = new OwnTransactions(jdbcTemplate);
    this.maxLen = maxLen;
  }

  @Override
  public JournalRef create(String key, Duration inactivityTtl) {
    JournalRef journal = new JournalRef(key, UUID.randomUUID().toString());
    long millis = inactivityTtl.toMillis();
    boolean created =
        transactions.inTransaction(statements -> {
          if (statements.update(CREATE, key, journal.token(), millis, millis) == 0) {
            return false;
          }
          // A dead journal that this one replaces must not leave its entries behind.
          statements.update(DELETE_ENTRIES_FOR_KEY, key);
          return true;
        });
    if (!created) {
      throw new JournalAlreadyExistsException(key);
    }
    return journal;
  }

  @Override
  public Optional<JournalRef> find(String key) {
    return transactions
        .query(
            "SELECT token FROM substrate_journal"
                + " WHERE key = ? AND (dies_at IS NULL OR dies_at > clock_timestamp())",
            (row, _) -> new JournalRef(key, row.getString("token")),
            key)
        .stream()
        .findFirst();
  }

  @Override
  public String append(JournalRef journal, byte[] data, Duration entryTtl) {
    List<String> id =
        transactions.query(
            APPEND,
            (row, _) -> row.getString("id"),
            journal.key(),
            journal.token(),
            data,
            millisOf(entryTtl));
    if (id.isEmpty()) {
      throw isComplete(journal)
          ? new JournalCompletedException(journal.key())
          : new JournalExpiredException(journal.key());
    }
    if (appendCounter.incrementAndGet() % TRIM_INTERVAL == 0) {
      trimOldEntries(journal.key());
    }
    return id.getFirst();
  }

  @Override
  public Comparator<String> idOrder() {
    return JournalIdOrder.byNumber();
  }

  @Override
  public List<RawJournalEntry> readAfter(JournalRef journal, String afterId) {
    return read(
        READ_AFTER, journal, journal.key(), journal.token(), Long.parseLong(afterId), MAX_READ);
  }

  @Override
  public List<RawJournalEntry> readLast(JournalRef journal, int count) {
    return read(READ_LAST, journal, journal.key(), journal.token(), count);
  }

  private List<RawJournalEntry> read(String sql, JournalRef journal, Object... arguments) {
    List<Optional<RawJournalEntry>> rows =
        transactions.query(sql, (row, _) -> entryOf(journal, row), arguments);
    if (rows.isEmpty()) {
      throw new JournalExpiredException(journal.key());
    }
    return rows.stream().flatMap(Optional::stream).toList();
  }

  @Override
  public void complete(JournalRef journal, Duration retentionTtl) {
    if (transactions.update(COMPLETE, millisOf(retentionTtl), journal.key(), journal.token())
        == 0) {
      throw new JournalExpiredException(journal.key());
    }
  }

  @Override
  public boolean isComplete(JournalRef journal) {
    return transactions
        .query(
            "SELECT completed FROM substrate_journal WHERE" + THE_LIVE_JOURNAL,
            (row, _) -> row.getBoolean("completed"),
            journal.key(),
            journal.token())
        .stream()
        .findFirst()
        .orElseThrow(() -> new JournalExpiredException(journal.key()));
  }

  @Override
  public boolean delete(JournalRef journal) {
    return transactions.inTransaction(statements -> {
      // The record first: whoever creates this name again waits until all of it is gone.
      int deleted =
          statements.update(
              "DELETE FROM substrate_journal WHERE key = ? AND token = ?",
              journal.key(),
              journal.token());
      if (deleted == 0) {
        return false;
      }
      statements.update(DELETE_ENTRIES_FOR_KEY, journal.key());
      return true;
    });
  }

  @Override
  public int sweep(int maxToSweep) {
    int swept = sweepDeadJournals(maxToSweep);
    if (swept < maxToSweep) {
      swept += transactions.update(SWEEP_ENTRIES, maxToSweep - swept);
    }
    return swept;
  }

  /**
   * Removes journals whose lease has run out, along with every entry they still hold. Entries of a
   * dead journal are unreachable whatever their own TTL says, so they go with it, in the same
   * transaction: a journal that takes over the name in between would lose its first entries.
   */
  private int sweepDeadJournals(int maxToSweep) {
    return transactions.inTransaction(statements -> {
      List<String> keys =
          statements.query(SWEEP_JOURNALS, (row, _) -> row.getString("key"), maxToSweep);
      for (String key : keys) {
        statements.update(DELETE_ENTRIES_FOR_KEY, key);
      }
      return keys.size();
    });
  }

  /** The entry is stored by now, so a failure is not the appender's. A later append trims again. */
  private void trimOldEntries(String key) {
    try {
      deleteOldEntries(key);
    } catch (DataAccessException e) {
      log.warn("Trimming journal '{}' failed; it is tried again later", key, e);
    }
  }

  private void deleteOldEntries(String key) {
    transactions.update(
        "DELETE FROM substrate_journal_entries WHERE key = ? AND id NOT IN"
            + " (SELECT id FROM substrate_journal_entries WHERE key = ? ORDER BY id DESC LIMIT ?)",
        key,
        key,
        maxLen);
  }

  /** A TTL in milliseconds, or {@code null} for {@code Duration.ZERO}, which means no TTL. */
  private static Long millisOf(Duration ttl) {
    return ttl.isZero() ? null : ttl.toMillis();
  }

  private static Optional<RawJournalEntry> entryOf(JournalRef journal, ResultSet row)
      throws SQLException {
    String id = row.getString("id");
    if (id == null) {
      return Optional.empty();
    }
    return Optional.of(
        new RawJournalEntry(
            id, journal.key(), row.getBytes("data"), row.getTimestamp("timestamp").toInstant()));
  }
}
