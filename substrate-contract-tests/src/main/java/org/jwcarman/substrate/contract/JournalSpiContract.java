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
package org.jwcarman.substrate.contract;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.JournalSpi;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.journal.JournalAlreadyExistsException;
import org.jwcarman.substrate.journal.JournalCompletedException;
import org.jwcarman.substrate.journal.JournalExpiredException;

/**
 * What every journal backend does, as {@link JournalSpi} states it. Each backend extends this with
 * a test against its real server. There is no way to leave out a rule.
 *
 * <p>Rule 9, on failures, needs a server that fails, so each backend tests it by itself.
 */
@DisplayNameGeneration(ReplaceUnderscores.class)
public abstract class JournalSpiContract {

  private static final Duration LONG = Duration.ofMinutes(10);

  /** Short enough to wait for, and long enough for a slow server to do something first. */
  private static final Duration SHORT = Duration.ofSeconds(1);

  private static final Duration SOON = Duration.ofSeconds(10);
  private static final int WRITERS = 8;

  /** Called for the tests to override only. */
  protected JournalSpiContract() {}

  /**
   * Returns the backend to test: the same one each time, during a test. Its store may hold other
   * journals.
   *
   * @return the backend
   */
  protected abstract JournalSpi spi();

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Rule_1_create {

    @Test
    void a_new_journal_is_found_by_its_key() {
      String key = newKey();
      assertThat(spi().find(key)).isEmpty();

      JournalRef created = spi().create(key, LONG);

      assertThat(created.key()).isEqualTo(key);
      assertThat(spi().find(key)).contains(created);
      assertThat(spi().readLast(created, 10)).isEmpty();
      assertThat(spi().isComplete(created)).isFalse();
    }

    @Test
    void a_live_journal_keeps_its_name() {
      JournalRef journal = create(LONG);
      String id = append(journal, "one", LONG);

      assertNameIsTaken(journal);

      assertThat(ids(all(journal))).containsExactly(id);
    }

    @Test
    void a_completed_journal_keeps_its_name() {
      JournalRef journal = create(LONG);
      spi().complete(journal, LONG);

      assertNameIsTaken(journal);

      assertThat(spi().isComplete(journal)).isTrue();
    }

    @Test
    void an_expired_journal_frees_its_name() {
      JournalRef journal = create(SHORT);
      append(journal, "old", LONG);
      awaitEnd(journal);

      assertStartsAfresh(journal);
    }

    @Test
    void a_completed_journal_frees_its_name_when_it_expires() {
      JournalRef journal = create(LONG);
      append(journal, "old", LONG);
      spi().complete(journal, SHORT);
      awaitEnd(journal);

      assertStartsAfresh(journal);
    }

    @Test
    void a_deleted_journal_frees_its_name() {
      JournalRef journal = create(LONG);
      append(journal, "old", LONG);
      spi().complete(journal, LONG);
      spi().delete(journal);

      assertStartsAfresh(journal);
    }

    @Test
    void one_of_many_creators_gets_a_new_name() {
      for (int round = 0; round < 20; round++) {
        assertOneCreatorWins(newKey());
      }
    }

    @Test
    void one_of_many_creators_gets_the_name_of_an_expired_journal() {
      List<JournalRef> expired = IntStream.range(0, 20).mapToObj(_ -> create(SHORT)).toList();
      expired.forEach(journal -> append(journal, "old", LONG));
      expired.forEach(JournalSpiContract.this::awaitEnd);

      expired.forEach(journal -> assertOneCreatorWins(journal.key()));
    }

    private void assertNameIsTaken(JournalRef journal) {
      String key = journal.key();
      assertThatExceptionOfType(JournalAlreadyExistsException.class)
          .isThrownBy(() -> spi().create(key, LONG));
      assertThat(spi().find(key)).contains(journal);
    }

    private void assertStartsAfresh(JournalRef old) {
      JournalRef journal = spi().create(old.key(), LONG);

      assertThat(journal).isNotEqualTo(old);
      assertThat(spi().find(old.key())).contains(journal);
      assertThat(all(journal)).isEmpty();
      assertThat(spi().isComplete(journal)).isFalse();
      String id = append(journal, "new", LONG);
      assertThat(ids(all(journal))).containsExactly(id);
    }

    /** The winner's journal must be the one that is there, with the entry it appended at once. */
    private void assertOneCreatorWins(String key) {
      List<String> entries =
          atOnce(
                  WRITERS,
                  _ -> {
                    try {
                      return append(spi().create(key, LONG), "first", LONG);
                    } catch (JournalAlreadyExistsException _) {
                      return "";
                    }
                  })
              .stream()
              .filter(id -> !id.isEmpty())
              .toList();

      assertThat(entries).hasSize(1);
      assertThat(ids(all(spi().find(key).orElseThrow()))).isEqualTo(entries);
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Rule_2_inactivity {

    @Test
    void a_journal_without_appends_expires() {
      JournalRef journal = create(SHORT);

      awaitEnd(journal);
    }

    @Test
    void an_entry_does_not_outlive_its_journal() {
      JournalRef journal = create(SHORT);
      append(journal, "one", LONG);
      append(journal, "two", Duration.ZERO);

      awaitEnd(journal);
    }

    @Test
    void an_append_starts_the_time_again() {
      JournalRef journal = create(SHORT.multipliedBy(2));
      List<String> ids = new ArrayList<>();
      Instant end = Instant.now().plus(SHORT.multipliedBy(3));
      while (Instant.now().isBefore(end)) {
        ids.add(append(journal, "again", LONG));
        pause(Duration.ofMillis(250));
      }

      assertThat(ids(all(journal))).isEqualTo(ids);
      awaitEnd(journal);
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Rule_3_entry_ttl {

    @Test
    void each_entry_has_a_lifetime_of_its_own() {
      JournalRef journal = create(LONG);
      String first = append(journal, "long", LONG);
      String second = append(journal, "short", SHORT);
      String third = append(journal, "as long as the journal", Duration.ZERO);

      awaitIds(journal, first, third);

      assertThat(ids(spi().readAfter(journal, first))).containsExactly(third);
      assertThat(ids(spi().readAfter(journal, second))).containsExactly(third);
      assertThat(ids(spi().readLast(journal, 2))).containsExactly(first, third);
    }

    @Test
    void a_journal_outlives_its_entries() {
      JournalRef journal = create(LONG);
      append(journal, "short", SHORT);
      awaitIds(journal);

      assertThat(spi().find(journal.key())).contains(journal);
      String id = append(journal, "next", LONG);
      assertThat(ids(all(journal))).containsExactly(id);
    }

    @Test
    void entries_of_a_completed_journal_expire_too() {
      JournalRef journal = create(LONG);
      String first = append(journal, "long", LONG);
      append(journal, "short", SHORT);
      spi().complete(journal, LONG);

      awaitIds(journal, first);

      assertThat(spi().isComplete(journal)).isTrue();
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Rule_4_complete {

    @Test
    void a_completed_journal_can_be_read_but_not_appended_to() {
      JournalRef journal = create(LONG);
      String id = append(journal, "one", LONG);

      spi().complete(journal, LONG);

      assertThatExceptionOfType(JournalCompletedException.class)
          .isThrownBy(() -> append(journal, "two", LONG));
      assertThat(spi().isComplete(journal)).isTrue();
      assertThat(ids(all(journal))).containsExactly(id);
    }

    @Test
    void a_longer_retention_replaces_the_deadline() {
      JournalRef journal = create(SHORT);
      String id = append(journal, "one", LONG);

      spi().complete(journal, LONG);

      pause(SHORT.multipliedBy(2));
      assertThat(ids(all(journal))).containsExactly(id);
      assertThat(spi().isComplete(journal)).isTrue();
    }

    @Test
    void a_shorter_retention_replaces_the_deadline() {
      JournalRef journal = create(LONG);
      append(journal, "one", LONG);
      append(journal, "two", Duration.ZERO);

      spi().complete(journal, SHORT);

      awaitEnd(journal);
    }

    @Test
    void a_retention_of_zero_keeps_the_journal() {
      JournalRef journal = create(SHORT);
      String id = append(journal, "one", Duration.ZERO);

      spi().complete(journal, Duration.ZERO);

      pause(SHORT.multipliedBy(2));
      assertThat(ids(all(journal))).containsExactly(id);
      assertThat(spi().isComplete(journal)).isTrue();
    }

    @Test
    void completing_again_counts_from_then() {
      JournalRef journal = create(LONG);
      spi().complete(journal, SHORT.multipliedBy(3));
      pause(SHORT.multipliedBy(2));

      spi().complete(journal, SHORT.multipliedBy(3));

      pause(SHORT.multipliedBy(2));
      assertThat(spi().isComplete(journal)).isTrue();
      awaitEnd(journal);
    }

    @Test
    void completing_again_can_shorten_the_retention() {
      JournalRef journal = create(LONG);
      String id = append(journal, "one", LONG);
      spi().complete(journal, Duration.ZERO);

      spi().complete(journal, SHORT);

      assertThat(ids(all(journal))).containsExactly(id);
      awaitEnd(journal);
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Rule_5_append_or_complete {

    /**
     * Every append either returns an ID that everybody can read, or finds the journal completed.
     */
    @Test
    void no_entry_is_lost_when_the_journal_completes() {
      for (int round = 0; round < 20; round++) {
        JournalRef journal = create(LONG);
        List<String> atCompletion = new ArrayList<>();
        AtomicInteger written = new AtomicInteger();
        AtomicBoolean completed = new AtomicBoolean();
        List<List<String>> appended =
            atOnce(
                WRITERS + 1,
                writer -> {
                  if (writer < WRITERS) {
                    return appendUntilCompleted(journal, written, completed);
                  }
                  while (written.get() < 50) {
                    Thread.onSpinWait(); // until everybody is at it
                  }
                  try {
                    spi().complete(journal, LONG);
                  } finally {
                    completed.set(true);
                  }
                  atCompletion.addAll(ids(all(journal)));
                  return List.of();
                });

        List<String> all = ids(all(journal));
        assertThat(all).isEqualTo(atCompletion);
        assertThat(all)
            .containsExactlyInAnyOrderElementsOf(appended.stream().flatMap(List::stream).toList());
      }
    }

    private List<String> appendUntilCompleted(
        JournalRef journal, AtomicInteger written, AtomicBoolean completed) {
      List<String> ids = new ArrayList<>();
      while (true) {
        boolean tooLate = completed.get();
        try {
          ids.add(append(journal, "entry", LONG));
          assertThat(tooLate).as("an append that began after complete is refused").isFalse();
          written.incrementAndGet();
        } catch (JournalCompletedException _) {
          return ids;
        }
      }
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Rule_6_expired_or_gone {

    @Test
    void after_the_deadline() {
      JournalRef journal = create(SHORT);
      String id = append(journal, "one", LONG);
      awaitEnd(journal);

      assertGone(journal, id);
    }

    @Test
    void after_a_sweep() {
      JournalRef journal = create(SHORT);
      String id = append(journal, "one", LONG);
      awaitEnd(journal);
      sweepAll();

      assertGone(journal, id);
      assertThat(spi().delete(journal)).isFalse();
    }

    @Test
    void after_a_delete() {
      JournalRef journal = create(LONG);
      String id = append(journal, "one", LONG);

      assertThat(spi().delete(journal)).isTrue();

      assertGone(journal, id);
      assertThat(spi().delete(journal)).isFalse();
    }

    @Test
    void a_reference_that_names_no_journal_deletes_nothing() {
      JournalRef journal = create(LONG);
      String id = append(journal, "one", LONG);

      assertThat(spi().delete(JournalRef.untold(journal.key()))).isFalse();
      assertThat(spi().delete(JournalRef.untold(newKey()))).isFalse();

      assertThat(ids(all(journal))).containsExactly(id);
    }

    @Test
    void after_a_completed_journal_is_deleted() {
      JournalRef journal = create(LONG);
      String id = append(journal, "one", LONG);
      spi().complete(journal, LONG);

      assertThat(spi().delete(journal)).isTrue();

      assertGone(journal, id);
    }

    @Test
    void an_old_journal_never_touches_the_new_one() {
      JournalRef old = create(LONG);
      String oldId = append(old, "old", LONG);
      spi().delete(old);
      JournalRef journal = spi().create(old.key(), LONG);
      String id = append(journal, "new", LONG);

      assertOperationsThrow(old, oldId);

      assertThat(spi().delete(old)).isFalse();
      assertThat(spi().find(old.key())).contains(journal);
      assertThat(ids(all(journal))).containsExactly(id);
      assertThat(spi().isComplete(journal)).isFalse();
    }

    @Test
    void a_sweep_leaves_live_journals_alone() {
      JournalRef expiring = create(SHORT);
      JournalRef journal = create(LONG);
      JournalRef completed = create(SHORT);
      String id = append(journal, "one", LONG);
      String last = append(completed, "one", Duration.ZERO);
      spi().complete(completed, Duration.ZERO);
      awaitEnd(expiring);

      sweepAll();

      assertThat(ids(all(journal))).containsExactly(id);
      assertThat(ids(all(completed))).containsExactly(last);
    }

    @Test
    void a_journal_created_during_a_sweep_survives_it() {
      List<JournalRef> expired = new ArrayList<>();
      for (int i = 0; i < 200; i++) {
        expired.add(create(SHORT));
        append(expired.getLast(), "old", LONG);
      }
      awaitEnd(expired.getLast());

      List<List<String>> appended =
          atOnce(
              3,
              thread -> {
                if (thread == 0) {
                  return expired.stream()
                      .map(old -> append(spi().create(old.key(), LONG), "new", LONG))
                      .toList();
                }
                while (spi().sweep(5) > 0) {
                  // in small steps, so that creators get in between
                }
                return List.of();
              });

      assertThat(expired)
          .extracting(old -> ids(all(spi().find(old.key()).orElseThrow())))
          .isEqualTo(appended.getFirst().stream().map(List::of).toList());
    }

    private void sweepAll() {
      while (spi().sweep(1_000) > 0) {
        // there may be more
      }
    }

    private void assertGone(JournalRef journal, String id) {
      assertThat(spi().find(journal.key())).isEmpty();
      assertOperationsThrow(journal, id);
    }

    private void assertOperationsThrow(JournalRef journal, String id) {
      assertExpired(() -> append(journal, "late", LONG));
      assertExpired(() -> spi().readAfter(journal, id));
      assertExpired(() -> spi().readLast(journal, 10));
      assertExpired(() -> spi().complete(journal, LONG));
      assertExpired(() -> spi().isComplete(journal));
    }

    private void assertExpired(ThrowingCallable operation) {
      assertThatExceptionOfType(JournalExpiredException.class).isThrownBy(operation);
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Rule_7_order {

    private static final int ENTRIES_PER_WRITER = 100;

    @Test
    void a_reader_that_follows_gets_every_entry_once_in_order() {
      JournalRef journal = create(LONG);
      AtomicInteger writing = new AtomicInteger(WRITERS);
      List<List<String>> results =
          atOnce(
              WRITERS + 1,
              thread -> thread < WRITERS ? appendMany(journal, writing) : follow(journal, writing));
      List<List<String>> appended = results.subList(0, WRITERS);
      List<String> read = results.getLast();

      assertThat(read)
          .isSortedAccordingTo(spi().idOrder())
          .doesNotHaveDuplicates()
          .containsExactlyInAnyOrderElementsOf(appended.stream().flatMap(List::stream).toList());
      assertThat(appended).allSatisfy(ids -> assertThat(ids).isSortedAccordingTo(spi().idOrder()));
      assertThat(ids(all(journal))).isEqualTo(read);
    }

    private List<String> appendMany(JournalRef journal, AtomicInteger writing) {
      try {
        return IntStream.range(0, ENTRIES_PER_WRITER)
            .mapToObj(i -> append(journal, "entry " + i, LONG))
            .toList();
      } finally {
        writing.decrementAndGet();
      }
    }

    /** Reads on from the last entry each time, until nobody writes and nothing comes. */
    private List<String> follow(JournalRef journal, AtomicInteger writing) {
      List<String> read = new ArrayList<>();
      while (true) {
        boolean finished = writing.get() == 0;
        List<String> batch =
            ids(read.isEmpty() ? all(journal) : spi().readAfter(journal, read.getLast()));
        if (batch.isEmpty() && finished) {
          return read;
        }
        read.addAll(batch);
      }
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Rule_8_ids {

    @Test
    void ids_go_on_when_a_name_is_used_again() {
      JournalRef deleted = create(LONG);
      String first = append(deleted, "one", LONG);
      spi().delete(deleted);
      JournalRef expiring = spi().create(deleted.key(), SHORT);
      String second = append(expiring, "two", LONG);
      awaitEnd(expiring);
      JournalRef journal = spi().create(deleted.key(), LONG);
      String third = append(journal, "three", LONG);

      assertThat(spi().idOrder().compare(first, second)).isNegative();
      assertThat(spi().idOrder().compare(second, third)).isNegative();
    }

    @Test
    void an_id_is_a_position_without_its_entry_too() {
      JournalRef journal = create(LONG);
      String expired = append(journal, "short", SHORT);
      awaitIds(journal);
      assertThat(spi().readAfter(journal, expired)).isEmpty();

      String id = append(journal, "next", LONG);

      assertThat(ids(spi().readAfter(journal, expired))).containsExactly(id);
      assertThat(spi().readAfter(journal, id)).isEmpty();
    }

    @Test
    void malformed_ids_are_refused() {
      var order = spi().idOrder();

      assertThatIllegalArgumentException()
          .isThrownBy(() -> order.compare("not an ID", "not an ID"));
      assertThatIllegalArgumentException().isThrownBy(() -> order.compare("", ""));
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Contents {

    @Test
    void an_entry_comes_back_as_it_was() {
      JournalRef journal = create(LONG);
      byte[] everyByte = new byte[256];
      IntStream.range(0, 256).forEach(i -> everyByte[i] = (byte) i);
      Instant before = Instant.now().minusSeconds(5);
      String id = spi().append(journal, everyByte, LONG);
      spi().append(journal, new byte[0], LONG);

      List<RawJournalEntry> entries = all(journal);

      assertThat(entries).hasSize(2);
      assertThat(entries.getFirst().id()).isEqualTo(id);
      assertThat(entries.getFirst().key()).isEqualTo(journal.key());
      assertThat(entries.getFirst().data()).isEqualTo(everyByte);
      assertThat(entries.getFirst().timestamp()).isBetween(before, Instant.now().plusSeconds(5));
      assertThat(entries.getLast().data()).isEmpty();
    }

    @Test
    void many_entries() {
      JournalRef journal = create(LONG);
      List<String> ids =
          IntStream.range(0, 2_500).mapToObj(i -> append(journal, "" + i, LONG)).toList();

      assertThat(ids(all(journal))).isEqualTo(ids);
      assertThat(ids(spi().readLast(journal, 10))).isEqualTo(ids.subList(2_490, 2_500));
      assertThat(readOn(journal, ids.getFirst())).isEqualTo(ids.subList(1, 2_500));
    }

    @Test
    void more_than_a_megabyte() {
      JournalRef journal = create(LONG);
      byte[] large = new byte[100_000];
      List<String> ids =
          IntStream.range(0, 15).mapToObj(_ -> spi().append(journal, large, LONG)).toList();

      assertThat(ids(all(journal))).isEqualTo(ids);
      assertThat(readOn(journal, ids.getFirst())).isEqualTo(ids.subList(1, 15));
    }

    /** A backend may return only part of what there is, but never nothing while there is more. */
    private List<String> readOn(JournalRef journal, String after) {
      List<String> read = new ArrayList<>();
      String position = after;
      while (true) {
        List<String> batch = ids(spi().readAfter(journal, position));
        if (batch.isEmpty()) {
          return read;
        }
        read.addAll(batch);
        position = batch.getLast();
      }
    }
  }

  private String newKey() {
    return spi().journalKey("contract-" + UUID.randomUUID());
  }

  private JournalRef create(Duration inactivityTtl) {
    return spi().create(newKey(), inactivityTtl);
  }

  private String append(JournalRef journal, String value, Duration ttl) {
    return spi().append(journal, value.getBytes(UTF_8), ttl);
  }

  private List<RawJournalEntry> all(JournalRef journal) {
    return spi().readLast(journal, Integer.MAX_VALUE);
  }

  private static List<String> ids(List<RawJournalEntry> entries) {
    return entries.stream().map(RawJournalEntry::id).toList();
  }

  private void awaitIds(JournalRef journal, String... ids) {
    await().atMost(SOON).untilAsserted(() -> assertThat(ids(all(journal))).containsExactly(ids));
  }

  private void awaitEnd(JournalRef journal) {
    await().atMost(SOON).until(() -> spi().find(journal.key()).isEmpty());
    assertThatExceptionOfType(JournalExpiredException.class).isThrownBy(() -> all(journal));
  }

  private static void pause(Duration duration) {
    await().pollDelay(duration).atMost(duration.plus(SOON)).until(() -> true);
  }

  private interface Work<R> {
    R run(int number);
  }

  /** Runs something on several threads that all begin at the same moment. */
  private static <R> List<R> atOnce(int threads, Work<R> work) {
    CyclicBarrier start = new CyclicBarrier(threads);
    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      List<Callable<R>> tasks =
          IntStream.range(0, threads)
              .<Callable<R>>mapToObj(number ->
                  () -> {
                    start.await();
                    return work.run(number);
                  })
              .toList();
      List<R> results = new ArrayList<>();
      for (Future<R> done : executor.invokeAll(tasks)) {
        results.add(done.get());
      }
      return results;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    } catch (ExecutionException e) {
      throw new AssertionError("A thread failed", e.getCause());
    }
  }
}
