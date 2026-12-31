# Shared Readers for Journals Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** All subscriptions of a journal on one node share one reader, so backend reads grow with journals instead of subscribers.

**Architecture:** `JournalReaders` holds at most one `JournalReader` for each key. The reader polls, keeps a short `JournalRun` of recent entries, and knows its members. Each subscription keeps its own thread, a `JournalFollower`, which takes entries from the run or reads the backend itself until it has caught up.

**Tech Stack:** Java 25 virtual threads, `ReentrantLock` and `Condition`, Spring Boot 4.2.1, JUnit, AssertJ, Awaitility, Testcontainers.

**Spec:** `docs/superpowers/specs/2026-12-31-shared-reader-design.md`. This plan covers step 1 of its "Order of work". Atoms and mailboxes get a plan of their own afterwards, and keep `FeederSupport` until then.

## Global Constraints

- Defaults: `poll-interval` 1 s; `substrate.subscription.error-after` 30 s, where 0 ends subscriptions at the first failure; a negative value stops startup.
- Retries after 1, 2, 4, then 5 seconds. Run limits: 5 seconds and 1 MB, always keeping the newest entry against the size limit. Deletion wait: 250 ms.
- The reader never blocks on a subscriber. No feeder, reader or callback thread is ever interrupted.
- No suppressed warnings, no star imports, no fully qualified type names in code. New test classes use snake_case names with `@DisplayNameGeneration(ReplaceUnderscores.class)`.
- The notifier SPI doesn't change. `JournalSpi` gains one default method.
- Every existing test passes unchanged, except those that expect `Errored` after a single failed read.
- Every commit ends with the session's `Co-Authored-By` line. One branch, `feat/shared-journal-readers`, and one pull request.
- Full build: `./mvnw -B -o -Pci verify -T 3`. One class: `./mvnw -B -o -pl substrate-core -am test -Dtest='Name*' -Dsurefire.failIfNoSpecifiedTests=false`.

## Review Focus

1. A journal deleted and created again while an old subscriber hasn't collected its end: the new subscriber gets every new entry (Task 5).
2. A client that resumes with a malformed `Last-Event-ID`: `IllegalArgumentException` from `subscribeAfter`, not a dead stream later (Task 6).
3. A subscriber whose queue is full when the journal is deleted: it ends, and the others were never held up (Task 6).
4. A subscription opened during an outage: it gets its own 30 seconds, and recovers without being reopened (Task 5).
5. A poll interval longer than 5 seconds: the run is still emptied after 5 (Task 5).

## Files

In `substrate-core/src/main/java/org/jwcarman/substrate/core/`:

| File | Responsibility |
|---|---|
| `journal/JournalRun.java` (new) | recent entries and the position they start at; no locking |
| `subscription/Outage.java` (new) | when to retry, and since when reads have failed |
| `journal/ReaderTimings.java` (new) | the times above in one record, so that tests can shorten them |
| `journal/JournalReader.java` (new) | one key: thread, members, ends |
| `journal/JournalReaders.java` (new) | one reader for each key |
| `journal/JournalFollower.java` (new) | one subscription: position, queue, own reads |
| `journal/DefaultJournal.java`, `JournalContext.java`, `DefaultJournalFactory.java` | use them |
| `journal/JournalSpi.java` | `idOrder()` |
| `subscription/DefaultBlockingSubscription.java` | an interrupted `next` stops the feeder |

All new classes are package-private, except `Outage` and `JournalReaders`.

---

### Task 1: Baseline measurements

**Files:** none in the repository. The harness lives in the scratchpad, and its results go into the pull request.

**Produces:** a program `Load <redis|postgresql> <scenario>` that prints commands per second, threads, heap after GC, and the median and 99th percentile delay from `append` to delivery.

- [ ] **Step 1:** Write it against `DefaultJournalFactory` with Testcontainers. Count Redis commands from `INFO commandstats`, and PostgreSQL calls by wrapping the `JournalSpi`. Scenarios, about 6 seconds each: 1,000 subscribers of one journal idle; the same with 2 appends a second; 1,000 journals with one subscriber each idle; the same with 1 append a second to each of 100; opening 1,000 subscriptions one after another; 100 subscribers resuming after an ID whose entry has expired.
- [ ] **Step 2:** Run each scenario twice on `main`. The two counts of idle reads must agree within 5%. Keep the table.

### Task 2: An interrupted `next` stops its feeder

**Files:** Modify `subscription/DefaultBlockingSubscription.java`; test in `subscription/DefaultBlockingSubscriptionTest.java`.

- [ ] **Step 1: Failing test.** Build a subscription with a counting `Runnable canceller`.

```java
@Test
void an_interrupted_next_stops_the_feeder() {
  Thread.currentThread().interrupt();
  subscription.next(Duration.ofSeconds(1));
  assertThat(Thread.interrupted()).isTrue();
  assertThat(cancellations).hasValue(1);
}
```

- [ ] **Step 2:** Run it. Expected: FAIL, 0 instead of 1. Add the same test with the interrupt arriving while `next` waits.
- [ ] **Step 3:** Run the canceller exactly once whenever the subscription becomes done, whichever way. `cancel()` still calls `markCancelled()` first.
- [ ] **Step 4:** Run `DefaultBlockingSubscriptionTest*`, `CallbackPumpSubscriptionTest*` and `FeederSupportTest*`. Expected: PASS.
- [ ] **Step 5:** Commit: `fix: stop the feeder when next is interrupted`.

### Task 3: The order of journal IDs

**Files:** Modify `journal/JournalSpi.java` and the journal SPIs of memory, Redis, PostgreSQL, NATS, Hazelcast, MongoDB, DynamoDB and Cassandra; test in each module's `*JournalSpiIT` and in the in-memory SPI's test. RabbitMQ no longer has a Journal.

**Produces:**

```java
/** The order in which readAfter returns IDs; compare throws IllegalArgumentException for an ID not in this backend's format. */
default Optional<Comparator<String>> idOrder() { return Optional.empty(); }
```

- [ ] **Step 1: Failing test,** the same in every module:

```java
@Test
void ids_compare_in_the_order_they_are_read() {
  spi.create(key, TTL);
  for (int i = 0; i < 200; i++) spi.append(key, bytes("e" + i), TTL);
  List<String> ids = spi.readLast(key, 200).stream().map(RawJournalEntry::id).toList();
  assertThat(ids.stream().sorted(spi.idOrder().orElseThrow())).containsExactlyElementsOf(ids);
}

@ParameterizedTest
@ValueSource(strings = {"", "$", "not-an-id"})
void an_id_in_another_format_is_rejected(String id) {
  Comparator<String> order = spi.idOrder().orElseThrow();
  assertThatIllegalArgumentException().isThrownBy(() -> order.compare(id, id));
}
```

- [ ] **Step 2:** Run. Expected: FAIL with `NoSuchElementException`.
- [ ] **Step 3:** Implement:
  - PostgreSQL, NATS, Hazelcast: as `long`. In-memory and Redis: two unsigned `long`s around `-`.
  - MongoDB, DynamoDB: `String.compareTo`, after checking for a lower-case UUID in canonical form.
  - Cassandra: by `UUID.timestamp()`, then by the low 8 bytes, each compared as a **signed** byte. Add a unit test with two UUIDs of the same timestamp whose low bytes are `0x7f…` and `0x80…`, and an IT that inserts both and reads them back in the comparator's order.
- [ ] **Step 4:** Run the modules' ITs side by side. Expected: PASS.
- [ ] **Step 5:** Commit: `feat: let a journal backend say how its IDs are ordered`.

### Task 4: The run and the outage

**Files:** Create `journal/JournalRun.java`, `subscription/Outage.java` and a test for each.

**Produces:**

```java
final class JournalRun {
  JournalRun(String start, Comparator<String> orderOrNull, Duration keepFor, long maxBytes);
  String position();                                   // the last entry's ID, or start
  void add(List<RawJournalEntry> entries, long nowNanos);
  void trim(long nowNanos);
  OptionalLong nanosUntilTrim(long nowNanos);          // empty when nothing is held
  Optional<List<RawJournalEntry>> after(String id);    // empty: the run can't tell, read the backend
}

public final class Outage {
  public Outage(Duration errorAfter);
  public Duration failed(long nowNanos);                             // how long to wait before the retry
  public void succeeded();
  public boolean isTooLongFor(long registeredAtNanos, long nowNanos); // from the later of the two
}
```

- [ ] **Step 1: Failing tests** for `JournalRun`, with IDs `"1"`, `"2"` and so on, and a numeric order:

| Test | Expected |
|---|---|
| `an_empty_run_has_nothing_after_its_start` | `after("5")` is `Optional.of(List.of())` for start `"5"` |
| `a_run_from_the_beginning_starts_at_null` | start `null`, entries 1 and 2: `after(null)` is `[1, 2]` |
| `entries_after_one_in_the_run` | start 5, entries 6, 7, 8: `after("6")` is `[7, 8]` |
| `a_position_between_entries_needs_the_order` | start 5, entries 6, 9: `after("7")` is `[9]` with an order, empty without |
| `a_position_past_the_run_has_nothing_yet` | `after("12")` is `Optional.of(List.of())` with an order |
| `a_position_before_the_run_is_unknown` | `after("4")` and `after(null)` are empty |
| `trimming_moves_the_start` | after `keepFor`: `position()` unchanged, `after("5")` empty, `after(position())` is `[]` |
| `the_size_limit_keeps_the_newest_entry` | two entries larger than `maxBytes`: only the last remains |

- [ ] **Step 2: Failing tests** for `Outage`: waits of 1, 2, 4, 5, 5 seconds; `succeeded` starts again at 1; 29 s after the first failure is not too long, 30 s is; a subscriber that registered 20 s into the outage has until 50 s; with `Duration.ZERO` the first failure is too long.
- [ ] **Step 3:** Run both. Expected: compilation fails. Implement, run again. Expected: PASS.
- [ ] **Step 4:** Commit: `feat: a short run of recent journal entries`.

### Task 5: The reader and its registry

**Files:** Create `journal/ReaderTimings.java`, `JournalReader.java`, `JournalReaders.java`; test `journal/JournalReaderTest.java`.

**Consumes:** `JournalRun`, `Outage`, `JournalSpi.idOrder()`, `Notifier.subscribeToJournal`.

**Produces:**

```java
record ReaderTimings(Duration pollInterval, Duration errorAfter, Duration keepFor, Duration deletionWait) {}

public final class JournalReaders {
  public JournalReaders(JournalSpi spi, Notifier notifier, Duration pollInterval, Duration errorAfter);
  JournalReaders(JournalSpi spi, Notifier notifier, ReaderTimings timings);   // for tests
  JournalReader.Member join(String key, Handoff<?> handoff);
  int size();                                                                 // keys with a reader
}

// JournalReader.Member, used by one follower
long publications();
Look look(String position);
boolean seed(String position);                 // true: the reader now starts here
void await(long seen, Duration atMost);        // until publications() != seen, an end, wake(), or the time
void wake();
void leave();                                  // may be called more than once

sealed interface Look {
  record Entries(List<RawJournalEntry> entries) implements Look {}
  record CaughtUp() implements Look {}         // wait
  record Elsewhere() implements Look {}        // read the backend from your own position
  record Completed(boolean caughtUp) implements Look {}  // false: read to the end first
  record GivenUp() implements Look {}          // join again
}
```

The algorithm that these signatures don't determine:

```
join:   readers.compute(key): keep the reader if tryAdd(member) succeeds, else a new one; start it after
        compute returns. tryAdd fails on a closed reader. member.joinedAt = passes.
close:  under the reader's lock closed = true; then readers.remove(key, this). Always in this order,
        and always before any member is ended.
pass:   passes++ (under the lock) BEFORE the first backend call; an end applies to members whose
        joinedAt < that number. The others see GivenUp and are woken at once.
        read until a read returns at most one entry; isComplete; if complete, read until empty.
        add entries to the run, publications++, signalAll after every read that returned something.
        a null position reads with readLast(key, Integer.MAX_VALUE).
expired: close, wait up to deletionWait for the notice, markExpired on the members it applies to.
deleted: on the notifier's thread: close, then markDeleted on ALL members.
failure: warn on the first; end each member with error(cause) for which the outage is too long, and
        remove it; wait Outage.failed(), cut short by a new member but not by a notification.
wait:   min(pollInterval, nanosUntilTrim) and trim without reading when only that ran out.
leave:  the last member closes the reader, also during a read.
finally: a reader whose thread ends without having closed closes, and ends its members with Errored.
```

Before a member seeds it, the reader doesn't read. Seeding starts a pass at once.

- [ ] **Step 1: Failing tests.** Use an `InMemoryJournalSpi` subclass whose reads can be counted, held by a latch, and made to fail, and `SingleSlotHandoff`s as handoffs. Shorten the timings to 100 ms, and never assert that something took less than a second.

| Test | Asserts |
|---|---|
| `members_of_one_key_share_a_reader` | 50 joins: `size()` 1; the idle reads in 10 intervals are at most 12 |
| `an_append_costs_one_shared_read` | 50 members, one append with a notification: at most 2 more `readAfter` calls, and `look` gives all of them the entry |
| `a_reader_does_not_read_before_it_is_seeded` | joined, not seeded: 0 reads after 3 intervals |
| `a_lost_notification_costs_one_interval` | an append directly through the SPI is published |
| `an_entry_published_before_the_wait_ends_it` | `seen = publications()`, append and publish, then `await(seen, 1 h)` returns |
| `the_run_empties_with_a_long_interval` | poll interval 1 h, `keepFor` 100 ms: `look` from the old position becomes `Elsewhere`, with no further read |
| `leaving_last_ends_the_reader` | `size()` 0, the notifier subscription is cancelled, the thread ends |
| `leaving_during_a_read_frees_the_key` | the read is held: a new `join` gets a reader that reads |
| `joining_while_the_last_one_leaves` | 2,000 rounds on two threads: every joined member still gets a later append |
| `late_members_survive_an_expiry` | join while the read that finds it expired is held: `GivenUp`, then a working reader; the earlier member ends `Expired` |
| `late_members_survive_a_completion` | the same for completion; the earlier member gets the last entries and then `Completed(true)` |
| `a_deletion_ends_everyone_and_frees_the_key` | `Deleted` for all; delete and create again, a new member gets entry 1 although the old handoff wasn't polled |
| `a_deletion_notice_after_the_read_is_not_an_expiry` | as `DeletionNoticeTest`, for two members |
| `a_short_outage_goes_unnoticed` | failures for less than `errorAfter`, then an append: delivered, nobody ended, one warning |
| `a_long_outage_ends_subscribers_one_by_one` | the first member ends `Errored` with the cause; one that joined later is still open, and recovers |
| `error_after_zero_ends_at_the_first_failure` | `Errored` after one failed read |
| `a_reader_that_dies_ends_its_members` | the SPI throws an `AssertionError`: `Errored`, `size()` 0 |

- [ ] **Step 2:** Run. Expected: compilation fails. Implement. Run `JournalReaderTest` 20 times. Expected: PASS every time.
- [ ] **Step 3:** Commit: `feat: one reader for each journal on a node`.

### Task 6: Subscriptions follow the shared reader

**Files:** Create `journal/JournalFollower.java`; modify `DefaultJournal.java`, `JournalContext.java`, `DefaultJournalFactory.java`, `autoconfigure/SubstrateProperties.java`, `SubstrateAutoConfiguration.java`, `substrate-defaults.properties`; test `journal/SharedJournalSubscriptionTest.java` and the existing suites.

**Produces:**
- `JournalFollower.start(key, spi, readers, handoff, decode, position, preload, timings)` returns the `Runnable` canceller.
- `JournalContext(spi, transformer, notifier, limits, readers, shutdownCoordinator)`. The constructor without `readers` stays and makes its own with the defaults. The one with `pollInterval`, which was never released, goes.
- `DefaultJournalFactory(..., limits, pollInterval, errorAfter, shutdownCoordinator)`; the six-argument one stays.
- `substrate.subscription.error-after`, as `SubstrateProperties.subscription().errorAfter()`.

The follower's loop:

```
deliver the preload; member = readers.join
while the handoff has no end:
  seen = member.publications()
  switch member.look(position):
    Entries        deliver each, moving the position
    CaughtUp       member.await(seen, forever)
    Completed      caughtUp ? markCompleted : read the backend until empty, then markCompleted
    GivenUp        member = readers.join again
    Elsewhere      read the backend; entries: deliver them
                   nothing: if !member.seed(position) then await(seen, pollInterval)
finally member.leave()
```

A read that fails follows an `Outage` of its own. One that finds the journal expired waits `deletionWait` for the notice, then marks `Expired`. A value that can't be decoded calls `handoff.error` at once. `seed` returning false because another member was first means look again, without waiting. The canceller calls `member.wake()`.

- [ ] **Step 1: Failing tests:**

| Test | Asserts |
|---|---|
| `idle_subscribers_share_their_reads` | 200 `subscribe()`s: at most 12 `readAfter` calls in 10 intervals, once all have started |
| `an_entry_appended_right_after_subscribe_arrives` | 1,000 rounds of `subscribe`, `append`, `next` with another subscriber already open: always the entry |
| `everyone_gets_everything_once_in_order` | 20 subscribers (from now, from the start, after a random ID, `subscribeLast(3)`; four of them slow, with a queue of 2) join at random moments while 5,000 entries are appended and the journal completes: each gets exactly the entries after its start, in order, then `Completed` |
| `the_last_entries_come_from_memory` | 200 caught-up subscribers, append and `complete`: at most 10 more reads |
| `a_slow_subscriber_holds_up_nobody` | one never polls with a queue of 1; the other gets 100 entries |
| `a_full_queue_does_not_block_a_deletion` | that slow one ends: its queued entry, then `Deleted` |
| `resuming_after_an_expired_entry_adds_no_reads` | 50 `subscribeAfter` with the ID of an expired entry on a quiet journal: at most 12 reads in 10 intervals after they caught up |
| `a_backend_without_an_order_still_works` | the same with `idOrder()` empty: all of them get the next append |
| `a_malformed_id_is_rejected_at_once` | `subscribeAfter("not-an-id")` throws `IllegalArgumentException`, blocking and callback |
| `one_failed_decoding_ends_one_subscription` | a codec that fails for one handle: the other subscriber gets the entry |
| `every_way_of_leaving_frees_the_reader` | `cancel`, `Completed`, `Expired`, `Deleted`, a failed decoding, an interrupted `next`, shutdown: `readers.size()` 0 each time |
| `error_after_is_configurable` | bound from properties; `-1s` stops the context from starting |

- [ ] **Step 2:** Run. Expected: compilation fails for the new types, and assertion failures once those are stubbed. Implement.
- [ ] **Step 3:** Run `SharedJournalSubscriptionTest` 20 times, then all of `substrate-core`. Expected: PASS. A changed existing test must be one that expected `Errored` after one failed read; use `errorAfter` zero there.
- [ ] **Step 4:** Commit: `feat: journal subscriptions share one reader per key`.

### Task 7: Backends say when a read failed

**Files:** Modify `NatsJournalSpi`, `HazelcastJournalSpi`, `PostgresJournalSpi`; tests in their unit tests and ITs.

- [ ] **Step 1: Failing tests:**
  - NATS: `readAfter`, `readLast`, `isComplete` and `exists` throw when the connection is closed. A read whose messages come later than `fetchTimeout` throws instead of returning part of them.
  - Hazelcast: a failed ringbuffer read throws if nothing was read before it; otherwise it returns what it has, as today.
  - PostgreSQL: 1,001 entries: `readAfter` returns the first 1,000, and then the last one.
- [ ] **Step 2:** Run. Expected: FAIL, with empty results where an exception is expected.
- [ ] **Step 3:** Implement. NATS: ask for the subject's last sequence (`JetStreamManagement.getLastMessage`, where "no message found", error 10037, means empty). If it isn't past `afterId`, return an empty list without creating a consumer. Otherwise read up to it, and throw if `nextMessage` returns null before that. The client returns null both for "no messages" and for a timeout, so null alone says nothing. `UncheckedIOException` and `IllegalStateException` as in `append`.
- [ ] **Step 4:** Run the three modules' suites side by side. Expected: PASS.
- [ ] **Step 5:** Commit: `fix: journal reads that fail no longer look empty`.

### Task 8: Measurements, documentation, full build

**Files:** `docs/concepts/index.md`, `docs/guides/operating.md`, `docs/reference/configuration.md`, `docs/primitives/journal.md`, `docs/backends/{postgresql,nats}.md`, `CHANGELOG.md`.

- [ ] **Step 1:** Repeat Task 1's scenarios twice on the branch. Must hold: one shared journal idle, about 2 calls a second instead of about 2,000; 1,000 journals with one subscriber each, no more idle reads than before (within 5%). Report any rise in threads, memory, opening time or delay to James **before** merging. If memory for many busy journals rises by more than 20%, stop and ask.
- [ ] **Step 2:** Documentation: what a journal subscription costs now, next to what an atom or mailbox subscription costs; `error-after`; a client timeout for the backend. Changelog: shared readers under "Changed"; under "Breaking changes", that one failed read no longer ends a journal subscription, that `subscribeAfter` rejects malformed IDs at once, and that failed NATS and Hazelcast reads throw.
- [ ] **Step 3:** Run the full build, `./mvnw -P release javadoc:jar -DskipTests`, and `mkdocs build --strict`. Expected: `BUILD SUCCESS`, 0 failures, no broken links.
- [ ] **Step 4:** Have the whole branch reviewed by someone who hasn't seen it, with the spec's "What would make this a failure" as the brief. Fix what it finds, with a failing test first.
- [ ] **Step 5:** Commit `docs: shared journal readers`, push, and open the pull request with the table of measurements. Merging needs James's go-ahead.
