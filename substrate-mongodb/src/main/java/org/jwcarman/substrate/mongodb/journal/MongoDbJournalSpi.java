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

import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.MongoDatabase;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.bson.Document;
import org.bson.types.Binary;
import org.jwcarman.substrate.core.journal.AbstractJournalSpi;
import org.jwcarman.substrate.core.journal.JournalIdOrder;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.journal.JournalAlreadyExistsException;
import org.jwcarman.substrate.journal.JournalCompletedException;
import org.jwcarman.substrate.journal.JournalExpiredException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.mongodb.MongoDatabaseFactory;
import org.springframework.data.mongodb.core.MongoTemplate;

/**
 * Journals in two MongoDB collections: one has a document for each journal, which also holds its
 * newest entries, and the other the older entries. An append changes only the journal's document,
 * so it needs no transaction, and a standalone server is enough.
 *
 * <p>Now and then an append moves the newest entries to the other collection. It stores them there
 * before it takes them out of the journal's document, so a reader that looks at the document first
 * finds every entry in one of the two.
 *
 * <p>No operation takes part in a transaction of the caller. Writes are confirmed by a majority of
 * the replica set, and only what a majority has is read.
 */
public class MongoDbJournalSpi extends AbstractJournalSpi {

  private static final Logger log = LoggerFactory.getLogger(MongoDbJournalSpi.class);

  /** The tail is moved when it has this many entries, and tried again after some more. */
  private static final int TAIL_LENGTH = 64;

  private static final int TRY_AGAIN_AFTER = 16;

  /** An append that took longer than this to move a tail could leave entries of a dead journal. */
  private static final Duration SWEEP_AGAIN_AFTER = Duration.ofHours(1);

  private final MongoDatabaseFactory factory;
  private final JournalRecords records;
  private final JournalEntries entries;

  /**
   * Creates the backend.
   *
   * @param mongoTemplate tells which database to use
   * @param prefix what the keys of journals begin with
   * @param collectionName the collection for the journals. Their older entries go to another, with
   *     {@code _entries} added to this name.
   */
  public MongoDbJournalSpi(MongoTemplate mongoTemplate, String prefix, String collectionName) {
    super(prefix);
    this.factory = mongoTemplate.getMongoDatabaseFactory();
    // Not the template's own methods: they join the caller's transaction.
    MongoDatabase configured = factory.getMongoDatabase();
    // The application's write concern can have a time limit. It stays.
    WriteConcern majority = configured.getWriteConcern().withW(WriteConcern.MAJORITY.getWString());
    MongoDatabase database =
        configured
            .withWriteConcern(majority)
            .withReadConcern(ReadConcern.MAJORITY)
            .withReadPreference(ReadPreference.primary());
    this.records = new JournalRecords(database.getCollection(collectionName));
    this.entries = new JournalEntries(database.getCollection(collectionName + "_entries"));
  }

  /** Creates the indexes that sweeping needs, and the one that lets MongoDB remove old entries. */
  public void ensureIndexes() {
    translated(() -> {
      records.ensureIndexes();
      entries.ensureIndexes();
      return true;
    });
  }

  @Override
  public JournalRef create(String key, Duration inactivityTtl) {
    return translated(() -> records.create(key, inactivityTtl))
        .orElseThrow(() -> new JournalAlreadyExistsException(key));
  }

  @Override
  public Optional<JournalRef> find(String key) {
    return translated(() -> records.find(key));
  }

  @Override
  public String append(JournalRef journal, byte[] data, Duration entryTtl) {
    return translated(() -> {
      Optional<Document> appended = records.append(journal, data, entryTtl);
      while (appended.isEmpty()) {
        makeRoom(journal);
        appended = records.append(journal, data, entryTtl);
      }
      long id = appended.get().getLong(JournalRecords.LAST);
      long length = id - appended.get().getLong(JournalRecords.MOVED);
      if (length >= TAIL_LENGTH && length % TRY_AGAIN_AFTER == 0) {
        tryToMoveTail(journal);
      }
      return Long.toString(id);
    });
  }

  /** Moves a full tail, unless the append was refused because the journal takes none. */
  private void makeRoom(JournalRef journal) {
    Document journalRecord =
        records.read(journal).orElseThrow(() -> new JournalExpiredException(journal.key()));
    if (journalRecord.getBoolean(JournalRecords.COMPLETED)) {
      throw new JournalCompletedException(journal.key());
    }
    moveTail(journal, journalRecord);
  }

  /** The entry is stored by now, so a failure is not the appender's. A later append tries again. */
  private void tryToMoveTail(JournalRef journal) {
    try {
      records.read(journal).ifPresent(journalRecord -> moveTail(journal, journalRecord));
    } catch (RuntimeException e) {
      log.warn(
          "Moving the newest entries of journal '{}' failed; it is tried again later",
          journal.key(),
          e);
    }
  }

  private void moveTail(JournalRef journal, Document journalRecord) {
    List<Document> tail = tailOf(journalRecord);
    if (!tail.isEmpty()) {
      entries.addAll(journal.token(), tail);
      records.dropTail(journal, journalRecord);
    }
  }

  @Override
  public Comparator<String> idOrder() {
    return JournalIdOrder.byNumber();
  }

  @Override
  public List<RawJournalEntry> readAfter(JournalRef journal, String afterId) {
    long after = Long.parseLong(afterId);
    return translated(() -> {
      Document journalRecord = readRecord(journal, after);
      long moved = journalRecord.getLong(JournalRecords.MOVED);
      JournalEntries.Page page = new JournalEntries.Page();
      if (after < moved) {
        entries.readInto(page, journal.token(), after, moved);
        requireStillLive(journal);
      }
      for (Document entry : tailOf(journalRecord)) {
        if (page.isFull()) {
          break;
        }
        page.add(entry);
      }
      return raw(journal, page.entries());
    });
  }

  @Override
  public List<RawJournalEntry> readLast(JournalRef journal, int count) {
    return translated(() -> {
      Document journalRecord = readRecord(journal, 0);
      List<Document> tail = tailOf(journalRecord);
      int wanted = Math.max(count, 0);
      if (tail.size() >= wanted) {
        return raw(journal, tail.subList(tail.size() - wanted, tail.size()));
      }
      List<Document> last =
          new ArrayList<>(
              entries
                  .last(
                      journal.token(),
                      journalRecord.getLong(JournalRecords.MOVED),
                      wanted - tail.size())
                  .reversed());
      requireStillLive(journal);
      last.addAll(tail);
      return raw(journal, last);
    });
  }

  private Document readRecord(JournalRef journal, long after) {
    return records
        .read(journal, after)
        .orElseThrow(() -> new JournalExpiredException(journal.key()));
  }

  /**
   * Whoever removes a journal's entries ends the journal first. So if it lives, none is missing.
   */
  private void requireStillLive(JournalRef journal) {
    if (!records.isLive(journal)) {
      throw new JournalExpiredException(journal.key());
    }
  }

  @Override
  public void complete(JournalRef journal, Duration retentionTtl) {
    if (!translated(() -> records.complete(journal, retentionTtl))) {
      throw new JournalExpiredException(journal.key());
    }
  }

  @Override
  public boolean isComplete(JournalRef journal) {
    return translated(() -> records.completion(journal))
        .orElseThrow(() -> new JournalExpiredException(journal.key()));
  }

  @Override
  public boolean delete(JournalRef journal) {
    return translated(() -> {
      if (!records.delete(journal)) {
        return false;
      }
      entries.removeAll(journal.token());
      return true;
    });
  }

  /**
   * Removes the entries of dead journals, and an hour later their records, once it has removed what
   * an append that was still moving entries may have left.
   */
  @Override
  public int sweep(int maxToSweep) {
    return translated(() -> {
      int swept = 0;
      for (Document buried : records.buryDead(maxToSweep)) {
        entries.removeAll(buried.getString(JournalRecords.TOKEN));
        swept += records.markSwept(buried) ? 1 : 0;
      }
      if (swept < maxToSweep) {
        for (Document old : records.sweptBefore(SWEEP_AGAIN_AFTER, maxToSweep - swept)) {
          entries.removeAll(old.getString(JournalRecords.TOKEN));
          swept += records.remove(old) ? 1 : 0;
        }
      }
      return swept;
    });
  }

  private static List<Document> tailOf(Document journalRecord) {
    return journalRecord.getList(JournalRecords.TAIL, Document.class);
  }

  private static List<RawJournalEntry> raw(JournalRef journal, List<Document> entries) {
    return entries.stream()
        .map(entry ->
            new RawJournalEntry(
                Long.toString(entry.getLong(JournalEntries.NUMBER)),
                journal.key(),
                entry.get(JournalEntries.DATA, Binary.class).getData(),
                entry.getDate(JournalEntries.TIME).toInstant()))
        .toList();
  }

  /** Throws the driver's exceptions as Spring's, as {@link MongoTemplate} does. */
  private <T> T translated(Supplier<T> operation) {
    try {
      return operation.get();
    } catch (RuntimeException e) {
      RuntimeException translated =
          factory.getExceptionTranslator().translateExceptionIfPossible(e);
      throw translated == null ? e : translated;
    }
  }
}
