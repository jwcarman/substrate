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

import com.datastax.oss.driver.api.core.ConsistencyLevel;
import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.DefaultConsistencyLevel;
import com.datastax.oss.driver.api.core.config.DefaultDriverOption;
import com.datastax.oss.driver.api.core.cql.BatchStatement;
import com.datastax.oss.driver.api.core.cql.BatchStatementBuilder;
import com.datastax.oss.driver.api.core.cql.DefaultBatchType;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.Row;
import com.datastax.oss.driver.api.core.cql.SimpleStatement;
import com.datastax.oss.driver.api.core.servererrors.QueryValidationException;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * The two tables and what is asked of them.
 *
 * <p>A journal is one partition of the first table: row 0 has its state, and each entry has a row.
 * The state is a row and not static columns, because reading those alone fails once many entries
 * have expired.
 *
 * <p>The second table lists the journals that have rows without a TTL, so that the sweep finds
 * them. Going through the first table for that fails once many journals have ended.
 *
 * <p>Everything asks for a quorum, whatever the driver's default is. Otherwise a read could miss
 * what has been written.
 */
final class JournalTables {

  static final int SHARDS = 16;

  private final CqlSession session;
  private final ConsistencyLevel quorum;
  private final ConsistencyLevel serial;

  private final PreparedStatement readState;
  private final PreparedStatement writeState;
  private final PreparedStatement readMark;
  private final PreparedStatement writeEntry;
  private final PreparedStatement readUp;
  private final PreparedStatement readDown;
  private final PreparedStatement removeRange;
  private final PreparedStatement list;
  private final PreparedStatement unlist;
  private final PreparedStatement readList;

  /** A journal on the list. */
  record Listed(String key, long start) {}

  /**
   * Creates the tables if asked to, and prepares the statements.
   *
   * @throws IllegalStateException if a table is missing or has other columns
   */
  JournalTables(CqlSession session, String table, boolean create) {
    this.session = session;
    boolean local =
        DefaultConsistencyLevel.LOCAL_SERIAL
            .name()
            .equals(
                session
                    .getContext()
                    .getConfig()
                    .getDefaultProfile()
                    .getString(DefaultDriverOption.REQUEST_SERIAL_CONSISTENCY));
    this.quorum = local ? ConsistencyLevel.LOCAL_QUORUM : ConsistencyLevel.QUORUM;
    this.serial = local ? ConsistencyLevel.LOCAL_SERIAL : ConsistencyLevel.SERIAL;
    String cleanup = table + "_cleanup";
    if (create) {
      create(table, cleanup);
    }
    try {
      readState =
          prepare(
              "SELECT kind, mark, start, last, deadline, inactivity, longest, largest, listed FROM "
                  + table
                  + " WHERE key = ? AND n = 0");
      writeState =
          prepare(
              "UPDATE "
                  + table
                  + " USING TTL ? SET kind = ?, mark = ?, start = ?, last = ?, deadline = ?,"
                  + " inactivity = ?, longest = ?, largest = ?, listed = ?"
                  + " WHERE key = ? AND n = 0 IF mark = ?");
      readMark = prepare("SELECT mark FROM " + table + " WHERE key = ? AND n = ?");
      writeEntry =
          prepare(
              "INSERT INTO "
                  + table
                  + " (key, n, mark, time, expires, data) VALUES (?, ?, ?, ?, ?, ?) USING TTL ?");
      String entries =
          "SELECT n, time, expires, data FROM " + table + " WHERE key = ? AND n > ? AND n <= ?";
      readUp = prepare(entries + " ORDER BY n ASC");
      readDown = prepare(entries + " ORDER BY n DESC");
      removeRange = prepare("DELETE FROM " + table + " WHERE key = ? AND n >= ? AND n <= ?");
      list = prepare("INSERT INTO " + cleanup + " (shard, key, start) VALUES (?, ?, ?)");
      unlist = prepare("DELETE FROM " + cleanup + " WHERE shard = ? AND key = ? AND start = ?");
      readList =
          prepare(
              "SELECT key, start FROM "
                  + cleanup
                  + " WHERE shard = ? AND (key, start) > (?, ?) LIMIT ?");
    } catch (QueryValidationException e) {
      throw new IllegalStateException(
          "Cassandra's tables '%s' and '%s' for journals are missing or have another layout: %s."
                  .formatted(table, cleanup, e.getMessage())
              + " Journals of Substrate 0.12 and earlier can't be read. Use another table name,"
              + " and create both tables as the documentation says or let Substrate create them.",
          e);
    }
  }

  private void create(String table, String cleanup) {
    session.execute(
        "CREATE TABLE IF NOT EXISTS "
            + table
            + " (key text, n bigint, kind text, mark uuid, start bigint, last bigint,"
            + " deadline bigint, inactivity bigint, longest bigint, largest int, listed boolean,"
            + " time bigint, expires bigint, data blob, PRIMARY KEY (key, n))");
    // With the usual grace period of ten days, reading past what was removed would fail. A removed
    // row that comes back does no harm here.
    session.execute(
        "CREATE TABLE IF NOT EXISTS "
            + cleanup
            + " (shard int, key text, start bigint, PRIMARY KEY (shard, key, start))"
            + " WITH gc_grace_seconds = 3600");
  }

  private PreparedStatement prepare(String cql) {
    return session.prepare(
        SimpleStatement.newInstance(cql)
            .setConsistencyLevel(quorum)
            .setSerialConsistencyLevel(serial)
            .setIdempotent(true)); // So the driver asks another node when one fails.
  }

  /** Reads a journal's state, which is {@link JournalState#NONE} if there is none. */
  JournalState read(String key) {
    Row row = session.execute(readState.bind(key)).one();
    if (row == null || row.isNull("mark")) {
      return JournalState.NONE;
    }
    return new JournalState(
        JournalState.Kind.valueOf(row.getString("kind")),
        row.getUuid("mark"),
        row.getLong("start"),
        row.getLong("last"),
        row.getLong("deadline"),
        row.getLong("inactivity"),
        row.getLong("longest"),
        row.getInt("largest"),
        row.getBoolean("listed"));
  }

  /**
   * Puts a state in the place of another, and makes the changes that belong to it. Nothing happens
   * if the other state is no longer there.
   *
   * @return whether the change was made
   */
  boolean replace(String key, JournalState old, JournalChange change) {
    JournalState next = change.next();
    BatchStatementBuilder batch =
        BatchStatement.builder(DefaultBatchType.UNLOGGED)
            .addStatement(
                writeState.bind(
                    next.ttl(),
                    next.kind().name(),
                    next.mark(),
                    next.start(),
                    next.last(),
                    next.deadline(),
                    next.inactivity(),
                    next.longest(),
                    next.largest(),
                    next.listed(),
                    key,
                    old.mark()));
    JournalEntry entry = change.entry();
    if (entry != null) {
      batch.addStatement(
          writeEntry.bind(
              key,
              entry.id(),
              next.mark(),
              entry.time(),
              entry.expires(),
              entry.data(),
              JournalEntry.ttl(entry.expires())));
    }
    if (next.kind() == JournalState.Kind.GONE) {
      batch.addStatement(removeRange.bind(key, next.start(), next.last()));
    }
    // If the driver repeated a change that was made, the answer would be that it wasn't.
    return session
        .execute(
            batch
                .setConsistencyLevel(quorum)
                .setSerialConsistencyLevel(serial)
                .setIdempotence(false)
                .build())
        .wasApplied();
  }

  /** Whether the entry with this ID was written along with a state that had this mark. */
  boolean isEntryOf(String key, long id, UUID mark) {
    Row row = session.execute(readMark.bind(key, id)).one();
    return row != null && Objects.equals(mark, row.getUuid("mark"));
  }

  /** Reads entries above one ID, up to another, in parts of so many. */
  Iterable<JournalEntry> entries(String key, long after, long last, boolean up, int part) {
    return session
        .execute((up ? readUp : readDown).bind(key, after, last).setPageSize(part))
        .map(row ->
            new JournalEntry(
                row.getLong("n"),
                row.getLong("time"),
                row.getLong("expires"),
                row.getByteBuffer("data")));
  }

  void removeEntries(String key, long first, long last) {
    session.execute(removeRange.bind(key, first, last));
  }

  /** Puts a journal on the list of those that have to be cleaned up. */
  void list(String key, long start) {
    session.execute(list.bind(shard(key), key, start));
  }

  void unlist(Listed journal) {
    session.execute(unlist.bind(shard(journal.key()), journal.key(), journal.start()));
  }

  /** Reads the next journals on the list. */
  List<Listed> listed(int shard, Listed after, int most) {
    return session.execute(readList.bind(shard, after.key(), after.start(), most)).all().stream()
        .map(row -> new Listed(row.getString("key"), row.getLong("start")))
        .toList();
  }

  private static int shard(String key) {
    return Math.floorMod(key.hashCode(), SHARDS);
  }
}
