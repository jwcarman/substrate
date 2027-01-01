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
import com.mongodb.MongoBulkWriteException;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.InsertManyOptions;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.bson.Document;
import org.bson.types.Binary;
import org.bson.types.MaxKey;
import org.bson.types.MinKey;

/**
 * The collection with one document for each entry that is no longer in its journal's tail. The
 * entries of a journal go by its token, so those of two journals with one name never mix.
 */
final class JournalEntries {

  static final String NUMBER = "n";
  static final String TIME = "time";
  static final String EXPIRES = "expires";
  static final String DATA = "data";

  private static final String ID = "_id";
  private static final String JOURNAL = "j";

  /** How many entries MongoDB sends at a time. */
  private static final int BATCH = 100;

  private final MongoCollection<Document> collection;

  JournalEntries(MongoCollection<Document> collection) {
    this.collection = collection;
  }

  void ensureIndexes() {
    collection.createIndex(
        new Document(EXPIRES, 1), new IndexOptions().expireAfter(0L, TimeUnit.SECONDS));
  }

  /** Stores entries of a tail. Those that are there already stay as they are. */
  void addAll(String token, List<Document> tail) {
    List<Document> entries =
        tail.stream()
            .map(entry ->
                new Document(ID, idOf(token, entry.get(NUMBER)))
                    .append(TIME, entry.get(TIME))
                    .append(EXPIRES, entry.get(EXPIRES))
                    .append(DATA, entry.get(DATA)))
            .toList();
    try {
      collection.insertMany(entries, new InsertManyOptions().ordered(false));
    } catch (MongoBulkWriteException e) {
      if (e.getWriteConcernError() != null
          || e.getWriteErrors().stream()
              .anyMatch(error -> error.getCategory() != ErrorCategory.DUPLICATE_KEY)) {
        throw e;
      }
    }
  }

  /** Reads entries with IDs above one and up to another, the oldest first, until a page is full. */
  void readInto(Page page, String token, long after, long upTo) {
    FindIterable<Document> found =
        readable(token, after, upTo).sort(new Document(ID, 1)).limit(page.room()).batchSize(BATCH);
    try (MongoCursor<Document> cursor = found.iterator()) {
      while (cursor.hasNext() && page.add(numbered(cursor.next()))) {
        // until the page is full
      }
    }
  }

  /** Returns the last entries with IDs up to one, the newest first. */
  List<Document> last(String token, long upTo, int count) {
    List<Document> entries = new ArrayList<>();
    for (Document entry : readable(token, 0, upTo).sort(new Document(ID, -1)).limit(count)) {
      entries.add(numbered(entry));
    }
    return entries;
  }

  private FindIterable<Document> readable(String token, long after, long upTo) {
    return collection.find(
        new Document(ID, new Document("$gt", idOf(token, after)).append("$lte", idOf(token, upTo)))
            .append(
                "$or",
                List.of(
                    new Document(EXPIRES, null),
                    new Document("$expr", new Document("$gt", List.of("$" + EXPIRES, "$$NOW"))))));
  }

  void removeAll(String token) {
    collection.deleteMany(
        new Document(
            ID,
            new Document("$gt", idOf(token, new MinKey()))
                .append("$lt", idOf(token, new MaxKey()))));
  }

  private static Document idOf(String token, Object number) {
    return new Document(JOURNAL, token).append(NUMBER, number);
  }

  /** Puts an entry's number where a tail has it. */
  private static Document numbered(Document entry) {
    return entry.append(NUMBER, entry.get(ID, Document.class).getLong(NUMBER));
  }

  /** Entries that are read together, in the form that they have in a tail. */
  static final class Page {

    private static final int MOST_ENTRIES = 1_000;
    private static final int MOST_BYTES = 1 << 20;

    private final List<Document> entries = new ArrayList<>();
    private int bytes;

    List<Document> entries() {
      return entries;
    }

    int room() {
      return MOST_ENTRIES - entries.size();
    }

    boolean isFull() {
      return entries.size() >= MOST_ENTRIES || bytes >= MOST_BYTES;
    }

    /** Adds an entry, and returns whether there is room for another. */
    boolean add(Document entry) {
      entries.add(entry);
      bytes += entry.get(DATA, Binary.class).length();
      return !isFull();
    }
  }
}
