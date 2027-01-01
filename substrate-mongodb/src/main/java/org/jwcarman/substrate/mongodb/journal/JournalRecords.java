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
package org.jwcarman.substrate.mongodb.journal;

import com.mongodb.ErrorCategory;
import com.mongodb.MongoWriteException;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.FindOneAndUpdateOptions;
import com.mongodb.client.model.ReturnDocument;
import com.mongodb.client.model.UpdateOptions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.bson.Document;
import org.bson.types.Binary;
import org.jwcarman.substrate.core.journal.JournalRef;

/**
 * The collection with one document for each journal. Besides what is known of the journal, the
 * document holds its newest entries, the <em>tail</em>: those with IDs above {@code moved}, up to
 * {@code last}. Everything that decides about a journal is one update of that document, and so
 * atomic without a transaction.
 *
 * <p>A journal lives until its {@code deadline}, by the server's clock. One that was deleted has a
 * deadline in 1970. Once dead, a journal can't come back: nothing but a live one is updated.
 *
 * <p>The collection also holds <em>leftovers</em>: records of dead journals whose name was used
 * again before a sweep removed their entries.
 */
final class JournalRecords {

  static final String TOKEN = "token";
  static final String LAST = "last";
  static final String MOVED = "moved";
  static final String TAIL = "tail";
  static final String BYTES = "bytes";
  static final String COMPLETED = "completed";

  private static final String ID = "_id";
  private static final String INACTIVITY = "inactivity";
  private static final String DEADLINE = "deadline";
  private static final String SWEPT = "swept";
  private static final String LEFTOVER = "leftover";

  private static final String SET = "$set";
  private static final String NOW = "$$NOW";
  private static final String EXPR = "$expr";
  private static final String ADD = "$add";
  private static final String FILTER = "$filter";

  /** The longest time that is added to a date: about 1,000 years. */
  private static final Duration LONGEST = Duration.ofDays(365_000);

  private static final Date LONG_AGO = new Date(0);

  /** How many IDs each millisecond has room for. */
  private static final long IDS_PER_MILLISECOND = 1_000_000;

  /** What an entry of a tail takes besides its data, and a little more. */
  private static final long BYTES_PER_ENTRY = 100;

  /** With more than this in the tail, an append has to move it first. */
  private static final int MOST_BYTES = 1 << 20;

  private final MongoCollection<Document> collection;

  JournalRecords(MongoCollection<Document> collection) {
    this.collection = collection;
  }

  void ensureIndexes() {
    collection.createIndex(new Document(SWEPT, 1).append(DEADLINE, 1));
  }

  /** Creates a journal, unless a live one has the key. */
  Optional<JournalRef> create(String key, Duration inactivityTtl) {
    JournalRef journal = new JournalRef(key, UUID.randomUUID().toString());
    List<Document> update = asNew(journal.token(), inactivityTtl);
    while (!insert(key, update)) {
      Optional<String> dead = bury(key);
      if (dead.isEmpty() && find(key).isPresent()) {
        return Optional.empty();
      }
      if (dead.isPresent() && replace(new JournalRef(key, dead.get()), update)) {
        break;
      }
      // Somebody else created or swept a journal with this key in the meantime.
    }
    return Optional.of(journal);
  }

  private static List<Document> asNew(String token, Duration inactivityTtl) {
    long inactivity = millisOf(inactivityTtl);
    Document first =
        new Document(
            "$max",
            Arrays.asList(
                new Document(
                    "$multiply", List.of(new Document("$toLong", NOW), IDS_PER_MILLISECOND)),
                "$" + LAST));
    return List.of(
        new Document(
            SET,
            new Document(TOKEN, token)
                .append(LAST, first)
                .append(INACTIVITY, inactivity)
                .append(DEADLINE, deadlineIn(inactivity))
                .append(COMPLETED, false)
                .append(TAIL, List.of())
                .append(BYTES, 0L)),
        new Document(SET, new Document(MOVED, "$" + LAST)),
        new Document("$unset", SWEPT));
  }

  /** Inserts a record whose times are the server's, which only an update can do. */
  private boolean insert(String key, List<Document> update) {
    try {
      collection.updateOne(
          new Document(ID, key).append(TOKEN, new Document("$exists", false)),
          update,
          new UpdateOptions().upsert(true));
      return true;
    } catch (MongoWriteException e) {
      return ifDuplicate(e);
    }
  }

  /** Returns false for a key that is already there, and throws every other error. */
  private static boolean ifDuplicate(MongoWriteException e) {
    if (e.getError().getCategory() == ErrorCategory.DUPLICATE_KEY) {
      return false;
    }
    throw e;
  }

  /** Makes sure that a dead journal stays dead, whatever the clock of a later primary says. */
  private Optional<String> bury(Object id) {
    return Optional.ofNullable(
            collection.findOneAndUpdate(
                dead().append(ID, id),
                new Document(SET, buried()),
                new FindOneAndUpdateOptions().projection(new Document(TOKEN, 1))))
        .map(found -> found.getString(TOKEN));
  }

  private static Document buried() {
    return new Document(DEADLINE, LONG_AGO).append(TAIL, List.of()).append(BYTES, 0L);
  }

  /** Gives the key of a buried journal to a new one, and leaves the sweep a note of the old. */
  private boolean replace(JournalRef old, List<Document> update) {
    Document leftover = new Document(ID, new Document(LEFTOVER, old.token()));
    try {
      collection.insertOne(leftover.append(TOKEN, old.token()).append(DEADLINE, LONG_AGO));
    } catch (MongoWriteException e) {
      ifDuplicate(e);
    }
    return collection
            .updateOne(new Document(ID, old.key()).append(TOKEN, old.token()), update)
            .getMatchedCount()
        > 0;
  }

  Optional<JournalRef> find(String key) {
    return Optional.ofNullable(
            collection.find(live().append(ID, key)).projection(new Document(TOKEN, 1)).first())
        .map(found -> new JournalRef(key, found.getString(TOKEN)));
  }

  /**
   * Adds an entry to the tail.
   *
   * @return the record with {@code last}, the entry's ID, and {@code moved}. It may have any other
   *     field too: after a lost answer, MongoDB repeats it without regard to what was asked for.
   *     Empty if the journal is gone, completed, or has a full tail.
   */
  Optional<Document> append(JournalRef journal, byte[] data, Duration entryTtl) {
    Document next = new Document(ADD, List.of("$" + LAST, 1L));
    Document entry =
        new Document(JournalEntries.NUMBER, next)
            .append(JournalEntries.TIME, NOW)
            .append(JournalEntries.EXPIRES, deadlineIn(millisOf(entryTtl)))
            .append(JournalEntries.DATA, new Binary(data));
    Document update =
        new Document(LAST, next)
            .append(
                DEADLINE,
                new Document(
                    "$cond",
                    Arrays.asList(
                        new Document("$eq", List.of("$" + INACTIVITY, 0L)),
                        null,
                        new Document(ADD, List.of(NOW, "$" + INACTIVITY)))))
            .append(BYTES, new Document(ADD, List.of("$" + BYTES, data.length + BYTES_PER_ENTRY)))
            .append(TAIL, new Document("$concatArrays", List.of("$" + TAIL, List.of(entry))));
    return Optional.ofNullable(
        collection.findOneAndUpdate(
            live(journal).append(COMPLETED, false).append(BYTES, new Document("$lte", MOST_BYTES)),
            List.of(new Document(SET, update)),
            new FindOneAndUpdateOptions()
                .returnDocument(ReturnDocument.AFTER)
                .projection(new Document(LAST, 1).append(MOVED, 1))));
  }

  /** Returns the journal's record with its whole tail, if it lives. */
  Optional<Document> read(JournalRef journal) {
    return Optional.ofNullable(collection.find(live(journal)).first());
  }

  /** Returns the journal's record with the entries of its tail after an ID that haven't expired. */
  Optional<Document> read(JournalRef journal, long afterId) {
    Document wanted =
        new Document(
            "$and",
            List.of(
                new Document("$gt", List.of("$$this." + JournalEntries.NUMBER, afterId)),
                new Document(
                    "$or",
                    Arrays.asList(
                        new Document(
                            "$eq", Arrays.asList("$$this." + JournalEntries.EXPIRES, null)),
                        new Document("$gt", List.of("$$this." + JournalEntries.EXPIRES, NOW))))));
    Document tail = new Document(FILTER, new Document("input", "$" + TAIL).append("cond", wanted));
    return Optional.ofNullable(
        collection
            .find(live(journal))
            .projection(new Document(MOVED, 1).append(TAIL, tail))
            .first());
  }

  boolean isLive(JournalRef journal) {
    return completion(journal).isPresent();
  }

  /** Returns whether the journal is completed, or nothing if it is gone. */
  Optional<Boolean> completion(JournalRef journal) {
    return Optional.ofNullable(
            collection.find(live(journal)).projection(new Document(COMPLETED, 1)).first())
        .map(found -> found.getBoolean(COMPLETED));
  }

  /** Takes the entries out of the tail that a record had, unless somebody else has done so. */
  void dropTail(JournalRef journal, Document read) {
    collection.updateOne(
        new Document(ID, journal.key())
            .append(TOKEN, journal.token())
            .append(MOVED, read.getLong(MOVED)),
        List.of(
            new Document(
                SET,
                new Document(MOVED, read.getLong(LAST))
                    .append(
                        BYTES, new Document("$subtract", List.of("$" + BYTES, read.getLong(BYTES))))
                    .append(
                        TAIL,
                        new Document(
                            FILTER,
                            new Document("input", "$" + TAIL)
                                .append(
                                    "cond",
                                    new Document(
                                        "$gt",
                                        List.of(
                                            "$$this." + JournalEntries.NUMBER,
                                            read.getLong(LAST)))))))));
  }

  boolean complete(JournalRef journal, Duration retentionTtl) {
    Document update =
        new Document(COMPLETED, true).append(DEADLINE, deadlineIn(millisOf(retentionTtl)));
    return collection.updateOne(live(journal), List.of(new Document(SET, update))).getMatchedCount()
        > 0;
  }

  boolean delete(JournalRef journal) {
    return collection.updateOne(live(journal), new Document(SET, buried())).getMatchedCount() > 0;
  }

  /** Buries some dead journals, and returns their records. */
  List<Document> buryDead(int atMost) {
    List<Document> buried = new ArrayList<>();
    Document unswept = dead().append(SWEPT, null);
    for (Document found :
        collection.find(unswept).projection(new Document(TOKEN, 1)).limit(atMost)) {
      // By now the key may belong to a new journal. Then the old one has a leftover.
      if (bury(found.get(ID)).filter(found.getString(TOKEN)::equals).isPresent()) {
        buried.add(found);
      }
    }
    return buried;
  }

  /** Notes that the entries of a buried journal have been removed. */
  boolean markSwept(Document buried) {
    return collection
            .updateOne(
                sameAs(buried).append(SWEPT, null),
                List.of(new Document(SET, new Document(SWEPT, NOW))))
            .getModifiedCount()
        > 0;
  }

  /** Returns records of journals whose entries were removed at least some time ago. */
  List<Document> sweptBefore(Duration ago, int atMost) {
    Document due =
        new Document(
            "$lte", List.of("$" + SWEPT, new Document("$subtract", List.of(NOW, ago.toMillis()))));
    return collection
        .find(new Document(SWEPT, new Document("$type", "date")).append(EXPR, due))
        .projection(new Document(TOKEN, 1))
        .limit(atMost)
        .into(new ArrayList<>());
  }

  boolean remove(Document swept) {
    return collection.deleteOne(sameAs(swept)).getDeletedCount() > 0;
  }

  private static Document sameAs(Document found) {
    return new Document(ID, found.get(ID)).append(TOKEN, found.getString(TOKEN));
  }

  private static Document live(JournalRef journal) {
    return live().append(ID, journal.key()).append(TOKEN, journal.token());
  }

  private static Document live() {
    return new Document("$or", List.of(new Document(DEADLINE, null), ifDeadline("$gt")));
  }

  private static Document dead() {
    return ifDeadline("$lte").append(DEADLINE, new Document("$type", "date"));
  }

  private static Document ifDeadline(String comparison) {
    return new Document(EXPR, new Document(comparison, List.of("$" + DEADLINE, NOW)));
  }

  /** An expression for a time from now, or {@code null}, which is none, for 0. */
  private static Document deadlineIn(long millis) {
    return millis == 0 ? null : new Document(ADD, List.of(NOW, millis));
  }

  /** The TTL in milliseconds, rounded up, so that a short one doesn't become none. */
  private static long millisOf(Duration ttl) {
    return ttl.compareTo(LONGEST) > 0 ? LONGEST.toMillis() : ttl.plusNanos(999_999).toMillis();
  }
}
