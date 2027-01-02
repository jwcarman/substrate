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
package org.jwcarman.substrate.cassandra.atom;

import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.PreparedStatement;
import com.datastax.oss.driver.api.core.cql.Row;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.Optional;
import org.jwcarman.substrate.atom.AtomAlreadyExistsException;
import org.jwcarman.substrate.cassandra.CassandraConsistency;
import org.jwcarman.substrate.cassandra.CassandraStatements;
import org.jwcarman.substrate.core.atom.AbstractAtomSpi;
import org.jwcarman.substrate.core.atom.CasResult;
import org.jwcarman.substrate.core.atom.RawAtom;

public class CassandraAtomSpi extends AbstractAtomSpi {

  private static final String FIELD_KEY = "key";
  private static final String FIELD_VALUE = "value";
  private static final String FIELD_TOKEN = "token";
  private static final String APPLIED_COLUMN = "[applied]";

  private final CqlSession session;
  private final PreparedStatement insertIfNotExists;
  private final PreparedStatement selectByKey;
  private final PreparedStatement updateIfExists;
  private final PreparedStatement updateIfToken;
  private final PreparedStatement deleteIfExists;

  /**
   * Creates the table if asked to, and prepares the statements.
   *
   * @param session the session to use, connected to a keyspace
   * @param prefix what the keys of atoms start with
   * @param tableName the table that stores the atoms
   * @param createTable whether to create the table if it doesn't exist
   */
  public CassandraAtomSpi(
      CqlSession session, String prefix, String tableName, boolean createTable) {
    super(prefix);
    this.session = session;
    CassandraStatements statements =
        new CassandraStatements(session, CassandraConsistency.of(session));
    if (createTable) {
      createTable(statements, tableName);
    }

    String quotedToken = q(FIELD_TOKEN);

    this.insertIfNotExists =
        statements.prepare(
            "INSERT INTO "
                + tableName
                + " ("
                + FIELD_KEY
                + ", "
                + FIELD_VALUE
                + ", "
                + quotedToken
                + ") VALUES (?, ?, ?) IF NOT EXISTS USING TTL ?",
            false);

    // Reads are idempotent, so the driver asks another node when one fails. If it repeated a
    // change that was made, the answer would be that it wasn't.
    this.selectByKey =
        statements.prepare(
            "SELECT "
                + FIELD_VALUE
                + ", "
                + quotedToken
                + " FROM "
                + tableName
                + " WHERE "
                + FIELD_KEY
                + " = ?",
            true);

    this.updateIfExists =
        statements.prepare(
            "UPDATE "
                + tableName
                + " USING TTL ? SET "
                + FIELD_VALUE
                + " = ?, "
                + quotedToken
                + " = ? WHERE "
                + FIELD_KEY
                + " = ? IF EXISTS",
            false);

    this.updateIfToken =
        statements.prepare(
            "UPDATE "
                + tableName
                + " USING TTL ? SET "
                + FIELD_VALUE
                + " = ?, "
                + quotedToken
                + " = ? WHERE "
                + FIELD_KEY
                + " = ? IF "
                + quotedToken
                + " = ?",
            false);

    this.deleteIfExists =
        statements.prepare(
            "DELETE FROM " + tableName + " WHERE " + FIELD_KEY + " = ? IF EXISTS", false);
  }

  private static void createTable(CassandraStatements statements, String tableName) {
    statements.createTable(
        "CREATE TABLE IF NOT EXISTS "
            + tableName
            + " ("
            + FIELD_KEY
            + " text PRIMARY KEY, "
            + FIELD_VALUE
            + " blob, "
            + q(FIELD_TOKEN)
            + " text)");
  }

  @Override
  public void create(String key, byte[] value, String token, Duration ttl) {
    Row row =
        session
            .execute(insertIfNotExists.bind(key, ByteBuffer.wrap(value), token, ttlSeconds(ttl)))
            .one();
    if (row != null && !row.getBoolean(APPLIED_COLUMN)) {
      throw new AtomAlreadyExistsException(key);
    }
  }

  @Override
  public Optional<RawAtom> read(String key) {
    Row row = session.execute(selectByKey.bind(key)).one();
    if (row == null) {
      return Optional.empty();
    }
    ByteBuffer buffer = row.getByteBuffer(FIELD_VALUE);
    if (buffer == null) {
      return Optional.empty();
    }
    return Optional.of(new RawAtom(toByteArray(buffer), row.getString(FIELD_TOKEN)));
  }

  @Override
  public boolean set(String key, byte[] value, String token, Duration ttl) {
    Row row =
        session
            .execute(updateIfExists.bind(ttlSeconds(ttl), ByteBuffer.wrap(value), token, key))
            .one();
    return row != null && row.getBoolean(APPLIED_COLUMN);
  }

  @Override
  public CasResult compareAndSet(
      String key, String expectedToken, byte[] value, String newToken, Duration ttl) {
    Row row =
        session
            .execute(
                updateIfToken.bind(
                    ttlSeconds(ttl), ByteBuffer.wrap(value), newToken, key, expectedToken))
            .one();
    if (row == null) {
      return CasResult.ABSENT;
    }
    if (row.getBoolean(APPLIED_COLUMN)) {
      return CasResult.COMMITTED;
    }
    if (!row.getColumnDefinitions().contains(FIELD_TOKEN)) {
      return CasResult.ABSENT;
    }
    return row.getString(FIELD_TOKEN) == null ? CasResult.ABSENT : CasResult.TOKEN_MISMATCH;
  }

  @Override
  public boolean touch(String key, Duration ttl) {
    Row existing = session.execute(selectByKey.bind(key)).one();
    if (existing == null) {
      return false;
    }
    ByteBuffer value = existing.getByteBuffer(FIELD_VALUE);
    if (value == null) {
      return false;
    }
    String token = existing.getString(FIELD_TOKEN);
    Row result =
        session.execute(updateIfToken.bind(ttlSeconds(ttl), value, token, key, token)).one();
    return result != null && result.getBoolean(APPLIED_COLUMN);
  }

  @Override
  public void delete(String key) {
    session.execute(deleteIfExists.bind(key));
  }

  @Override
  public boolean exists(String key) {
    Row row = session.execute(selectByKey.bind(key)).one();
    return row != null && row.getByteBuffer(FIELD_VALUE) != null;
  }

  private static int ttlSeconds(Duration ttl) {
    return Math.max((int) ttl.toSeconds(), 1);
  }

  private static byte[] toByteArray(ByteBuffer buffer) {
    byte[] bytes = new byte[buffer.remaining()];
    buffer.get(bytes);
    return bytes;
  }

  private static String q(String identifier) {
    return "\"" + identifier + "\"";
  }
}
