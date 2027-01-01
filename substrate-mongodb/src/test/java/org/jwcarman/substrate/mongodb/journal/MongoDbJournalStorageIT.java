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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.awaitility.Awaitility.await;

import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Updates;
import com.mongodb.event.CommandListener;
import com.mongodb.event.CommandStartedEvent;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;
import org.bson.BsonDocument;
import org.bson.BsonInt32;
import org.bson.BsonString;
import org.bson.BsonValue;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.journal.JournalExpiredException;
import org.jwcarman.substrate.mongodb.MongoDbTestContainer;
import org.springframework.dao.DataAccessException;
import org.springframework.data.mongodb.MongoTransactionManager;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.transaction.support.TransactionTemplate;

@DisplayNameGeneration(ReplaceUnderscores.class)
class MongoDbJournalStorageIT {

  private static final Duration LONG = Duration.ofMinutes(10);
  private static final Duration SHORT = Duration.ofSeconds(1);

  private final MongoTemplate mongo = MongoDbTestContainer.replicaSet();
  private final String name = "storage_" + UUID.randomUUID().toString().replace('-', '_');
  private final MongoDbJournalSpi spi = new MongoDbJournalSpi(mongo, "storage:", name);
  private final MongoCollection<Document> records = mongo.getCollection(name);
  private final MongoCollection<Document> entries = mongo.getCollection(name + "_entries");

  private JournalRef journal;

  @BeforeEach
  void create() {
    spi.ensureIndexes();
    journal = spi.create("storage:journal", LONG);
  }

  @Nested
  class The_tail {

    @Test
    void stays_short() {
      List<String> ids = append(journal, 200);

      assertThat(tail()).hasSizeLessThan(80);
      assertThat(entries.countDocuments()).isGreaterThan(120);
      assertThat(ids(readAll(journal))).isEqualTo(ids);
      assertThat(ids(spi.readLast(journal, 150))).isEqualTo(ids.subList(50, 200));
      assertThat(ids(spi.readLast(journal, 3))).isEqualTo(ids.subList(197, 200));
    }

    @Test
    void moved_halfway_is_read_once() {
      List<String> ids = append(journal, 30);
      entries.insertMany(tail().stream().map(entry -> moved(journal, entry)).toList());

      assertThat(ids(readAll(journal))).isEqualTo(ids);
      assertThat(ids(spi.readLast(journal, 100))).isEqualTo(ids);

      ids.addAll(append(journal, 100));
      assertThat(ids(readAll(journal))).isEqualTo(ids);
      assertThat(entries.countDocuments() + tail().size()).isEqualTo(130);
    }

    @Test
    void can_be_moved_by_several_at_once() throws Exception {
      int threads = 8;
      try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
        List<Future<List<String>>> appended =
            IntStream.range(0, threads)
                .mapToObj(_ -> pool.submit(() -> append(journal, 300)))
                .toList();
        List<String> ids = new ArrayList<>();
        for (Future<List<String>> some : appended) {
          ids.addAll(some.get());
        }
        ids.sort(spi.idOrder());

        assertThat(ids(readAll(journal))).isEqualTo(ids).hasSize(threads * 300);
        assertThat(entries.countDocuments() + tail().size()).isEqualTo(threads * 300L);
      }
    }

    @Test
    void that_cannot_be_moved_does_not_fail_the_append() {
      refuseEntries("error");
      List<String> ids = append(journal, 100);

      assertThat(ids(readAll(journal))).isEqualTo(ids).hasSize(100);

      refuseEntries("off");
      ids.addAll(append(journal, 16));
      assertThat(tail()).hasSizeLessThan(16);
      assertThat(ids(readAll(journal))).isEqualTo(ids);
    }

    @Test
    void that_cannot_be_moved_and_is_full_fails_the_append() {
      refuseEntries("error");
      byte[] large = new byte[(1 << 20) - 150];
      spi.append(journal, large, LONG);
      spi.append(journal, new byte[1], LONG);

      assertThatExceptionOfType(DataAccessException.class)
          .isThrownBy(() -> spi.append(journal, large, LONG));
      assertThat(readAll(journal)).hasSize(2);
    }

    /** MongoDB refuses documents of 16 MB, so the tail has to know how large it is. */
    @Test
    void counts_what_its_entries_take_besides_their_data() {
      for (int i = 0; i < 20; i++) {
        spi.append(journal, new byte[0], LONG);
      }

      Document measured =
          records
              .aggregate(
                  List.of(
                      new Document("$match", new Document("_id", journal.key())),
                      new Document(
                          "$project",
                          new Document("bytes", 1)
                              .append("size", new Document("$bsonSize", "$$ROOT")))))
              .first();
      assertThat(measured.getLong("bytes")).isGreaterThan(measured.getInteger("size") - 300L);
    }

    private void refuseEntries(String action) {
      mongo
          .getDb()
          .runCommand(
              new Document("collMod", name + "_entries")
                  .append("validator", new Document("impossible", 1))
                  .append("validationAction", action.equals("off") ? "warn" : action));
    }
  }

  @Nested
  class Large_entries {

    @Test
    void fit() {
      List<String> ids = new ArrayList<>();
      for (int i = 0; i < 40; i++) {
        ids.add(spi.append(journal, filled(1 << 20, i), LONG));
      }
      ids.add(spi.append(journal, filled(14 << 20, 40), LONG));
      ids.add(spi.append(journal, filled(14 << 20, 41), LONG));

      List<RawJournalEntry> all = readAll(journal);
      assertThat(ids(all)).isEqualTo(ids);
      assertThat(all.getLast().data()).isEqualTo(filled(14 << 20, 41));
    }

    @Test
    void come_in_pages_of_about_a_megabyte() {
      for (int i = 0; i < 20; i++) {
        spi.append(journal, filled(300_000, i), LONG);
      }

      assertThat(spi.readAfter(journal, "0")).hasSize(4);
      assertThat(readAll(journal)).hasSize(20);
    }

    private byte[] filled(int size, int with) {
      byte[] data = new byte[size];
      data[size - 1] = (byte) with;
      return data;
    }
  }

  @Nested
  class Ended_journals {

    @Test
    void are_not_read_while_their_entries_go() {
      List<String> ids = append(journal, 200);
      MongoDbJournalSpi reader = readerThatIsOvertakenByADelete();

      assertThat(ids(readAll(journal))).isEqualTo(ids);
      assertThatExceptionOfType(JournalExpiredException.class)
          .isThrownBy(() -> reader.readAfter(journal, "0"));
    }

    @Test
    void are_not_read_backwards_while_their_entries_go() {
      append(journal, 200);
      MongoDbJournalSpi reader = readerThatIsOvertakenByADelete();

      assertThatExceptionOfType(JournalExpiredException.class)
          .isThrownBy(() -> reader.readLast(journal, 150));
    }

    /** Deletes the journal when the reader has read its record, and now asks for its entries. */
    private MongoDbJournalSpi readerThatIsOvertakenByADelete() {
      CommandListener listener =
          new CommandListener() {
            @Override
            public void commandStarted(CommandStartedEvent event) {
              BsonValue collection = event.getCommand().get("find");
              if (new BsonString(name + "_entries").equals(collection)) {
                spi.delete(journal);
              }
            }
          };
      return new MongoDbJournalSpi(MongoDbTestContainer.replicaSet(listener), "storage:", name);
    }

    @Test
    void leave_nothing_behind_when_the_name_is_used_again() {
      JournalRef old = spi.create("storage:again", SHORT);
      append(old, 200);
      await().until(() -> spi.find(old.key()).isEmpty());

      JournalRef next = spi.create(old.key(), LONG);
      List<String> ids = append(next, 100);
      sweepAll();

      assertThat(entriesOf(old)).isZero();
      assertThat(ids(readAll(next))).isEqualTo(ids);
      assertThat(records.countDocuments()).isEqualTo(3);

      anHourPasses();
      sweepAll();
      assertThat(records.countDocuments()).isEqualTo(2);
      assertThat(ids(readAll(next))).isEqualTo(ids);
    }

    @Test
    void lose_entries_that_were_moved_too_late() {
      append(journal, 10);
      List<Document> late = tail().stream().map(entry -> moved(journal, entry)).toList();
      assertThat(spi.delete(journal)).isTrue();
      sweepAll();
      entries.insertMany(late);

      sweepAll();
      assertThat(entriesOf(journal)).isEqualTo(10);

      anHourPasses();
      sweepAll();
      assertThat(entriesOf(journal)).isZero();
      assertThat(records.countDocuments()).isZero();
    }

    @Test
    void are_swept_no_more_at_a_time_than_asked_for() {
      for (int i = 0; i < 5; i++) {
        spi.delete(spi.create("storage:many-" + i, LONG));
      }

      assertThat(spi.sweep(3)).isEqualTo(3);
      assertThat(spi.sweep(3)).isEqualTo(2);
      assertThat(spi.sweep(3)).isZero();
    }

    private void anHourPasses() {
      records.updateMany(
          new Document("swept", new Document("$type", "date")),
          Updates.set("swept", Date.from(Instant.now().minus(Duration.ofMinutes(61)))));
    }

    private void sweepAll() {
      while (spi.sweep(100) > 0) {
        // there may be more
      }
    }

    private long entriesOf(JournalRef of) {
      return entries.countDocuments(new Document("_id.j", of.token()));
    }
  }

  @Nested
  class Transactions_and_retries {

    @Test
    void an_append_survives_the_callers_rollback() {
      TransactionTemplate transaction =
          new TransactionTemplate(new MongoTransactionManager(mongo.getMongoDatabaseFactory()));
      String other = name + "_other";
      mongo.createCollection(other);

      String id =
          transaction.execute(status -> {
            mongo.insert(new Document("a", 1), other);
            String appended = spi.append(journal, bytes("kept"), LONG);
            status.setRollbackOnly();
            return appended;
          });

      assertThat(mongo.getCollection(other).countDocuments()).isZero();
      assertThat(ids(readAll(journal))).containsExactly(id);
    }

    @Test
    void an_append_sent_twice_is_stored_once() {
      append(journal, 3);
      answerOnceWithAnError();

      String id = spi.append(journal, bytes("once"), LONG);

      List<RawJournalEntry> all = readAll(journal);
      assertThat(all).hasSize(4);
      assertThat(all.getLast().id()).isEqualTo(id);
      assertThat(all.getLast().data()).isEqualTo(bytes("once"));
    }

    @Test
    void a_create_sent_twice_succeeds() {
      answerOnceWithAnError();

      JournalRef created = spi.create("storage:twice", LONG);

      assertThat(spi.find("storage:twice")).contains(created);
    }

    /**
     * The server does what it is told, but says that it is shutting down, so the driver repeats.
     */
    private void answerOnceWithAnError() {
      mongo
          .getMongoDatabaseFactory()
          .getMongoDatabase("admin")
          .runCommand(
              new Document("configureFailPoint", "failCommand")
                  .append("mode", new Document("times", 1))
                  .append(
                      "data",
                      new Document("failCommands", List.of("findAndModify", "update"))
                          .append(
                              "writeConcernError",
                              new Document("code", 91)
                                  .append("errmsg", "test")
                                  .append("errorLabels", List.of("RetryableWriteError")))));
    }
  }

  @Nested
  class Ttls {

    @Test
    void below_a_millisecond_are_not_none() {
      JournalRef brief = spi.create("storage:brief", Duration.ofNanos(1));

      await().atMost(Duration.ofSeconds(2)).until(() -> spi.find(brief.key()).isEmpty());
    }

    @Test
    void of_any_length_are_taken() {
      JournalRef lasting = spi.create("storage:lasting", Duration.ofSeconds(Long.MAX_VALUE));
      String id = spi.append(lasting, bytes("lasting"), Duration.ofSeconds(Long.MAX_VALUE));
      spi.complete(lasting, Duration.ofSeconds(Long.MAX_VALUE));

      assertThat(ids(readAll(lasting))).containsExactly(id);
    }

    @Test
    void of_zero_mean_that_a_journal_stays() {
      JournalRef lasting = spi.create("storage:staying", Duration.ZERO);
      String id = spi.append(lasting, bytes("staying"), Duration.ZERO);
      spi.sweep(100);

      assertThat(ids(readAll(lasting))).containsExactly(id);
    }
  }

  @Nested
  class Everything_else {

    @Test
    void documents_of_an_earlier_version_are_ignored() {
      Document old =
          new Document("key", "storage:old")
              .append("entryId", UUID.randomUUID().toString())
              .append("timestamp", new Date())
              .append("expireAt", new Date(0));
      records.insertOne(old);

      assertThat(spi.find("storage:old")).isEmpty();
      assertThat(spi.sweep(100)).isZero();
      JournalRef next = spi.create("storage:old", LONG);
      assertThat(readAll(next)).isEmpty();
      assertThat(records.countDocuments(new Document("_id", old.get("_id")))).isOne();
    }

    @Test
    void indexes_can_be_ensured_again() {
      assertThatCode(spi::ensureIndexes).doesNotThrowAnyException();
      assertThat(indexesOf(records)).contains(new Document("swept", 1).append("deadline", 1));
      assertThat(indexesOf(entries)).contains(new Document("expires", 1));
    }

    /** Without a limit, a write waits for ever while too few members are there to confirm it. */
    @Test
    void writes_wait_for_a_majority_as_long_as_the_application_allows() {
      List<BsonValue> concerns = new CopyOnWriteArrayList<>();
      CommandListener listener =
          new CommandListener() {
            @Override
            public void commandStarted(CommandStartedEvent event) {
              if (event.getCommandName().equals("findAndModify")) {
                concerns.add(event.getCommand().getDocument("writeConcern").clone());
              }
            }
          };
      MongoTemplate limited = MongoDbTestContainer.replicaSet(listener, "?w=1&wtimeoutMS=4321");

      new MongoDbJournalSpi(limited, "storage:", name).append(journal, bytes("a"), LONG);

      assertThat(concerns)
          .containsExactly(
              new BsonDocument("w", new BsonString("majority"))
                  .append("wtimeout", new BsonInt32(4321)));
    }

    @Test
    void keys_begin_with_the_prefix() {
      assertThat(spi.journalKey("a")).isEqualTo("storage:a");
    }

    @Test
    void an_id_in_another_format_is_rejected() {
      Comparator<String> order = spi.idOrder();
      assertThatIllegalArgumentException().isThrownBy(() -> order.compare("x", "x"));
    }

    private List<Document> indexesOf(MongoCollection<Document> collection) {
      return collection.listIndexes().into(new ArrayList<>()).stream()
          .map(index -> index.get("key", Document.class))
          .toList();
    }
  }

  private List<String> append(JournalRef to, int count) {
    List<String> ids = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      ids.add(spi.append(to, bytes("entry " + i), LONG));
    }
    return ids;
  }

  private List<RawJournalEntry> readAll(JournalRef from) {
    List<RawJournalEntry> all = new ArrayList<>();
    List<RawJournalEntry> page = spi.readAfter(from, "0");
    while (!page.isEmpty()) {
      all.addAll(page);
      page = spi.readAfter(from, page.getLast().id());
    }
    return all;
  }

  private List<Document> tail() {
    return records.find(new Document("_id", journal.key())).first().getList("tail", Document.class);
  }

  /** An entry of a tail, as it is stored once it has been moved. */
  private static Document moved(JournalRef of, Document entry) {
    return new Document("_id", new Document("j", of.token()).append("n", entry.getLong("n")))
        .append("time", entry.get("time"))
        .append("expires", entry.get("expires"))
        .append("data", entry.get("data"));
  }

  private static List<String> ids(List<RawJournalEntry> entries) {
    return entries.stream().map(RawJournalEntry::id).toList();
  }

  private static byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }
}
