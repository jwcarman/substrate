# Shared Readers for Atoms and Mailboxes Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** All subscriptions of an atom or a mailbox on one node share one reader, and a blocking subscription no longer needs a thread of its own.

**Architecture:** What `JournalReader` knows about members, passes, ends and outages moves into a base class, `SharedReader`, without changing how journals behave. A `StateReader` on top of it reads the newest state of one key and puts the raw state into each subscriber's slot. The subscriber decodes it itself, on the thread that calls `next`.

**Tech Stack:** Java 25 virtual threads, `ReentrantLock` and `Condition`, Spring Boot 4.2.1, JUnit, AssertJ, Awaitility, Testcontainers.

**Spec:** `docs/superpowers/specs/2026-12-31-shared-reader-design.md`. This plan covers step 2 of its "Order of work", and the documentation (step 3) for atoms and mailboxes.

## Global Constraints

- Starts from `main` once pull request 36 (journals) is merged. One branch, `feat/shared-state-readers`, and one pull request.
- `substrate.subscription.error-after` (30 s; 0 ends at the first failure) now applies to atoms and mailboxes too. Retries after 1, 2, 4, then 5 seconds. Deletion wait: 250 ms. There is no new setting.
- The reader never waits for a subscriber and never decodes. No reader or callback thread is ever interrupted.
- No backend, notifier, handoff or codec is called while a reader's lock is held.
- The notifier SPI and the storage SPIs don't change.
- No suppressed warnings, no star imports, no fully qualified type names in code. New test classes use snake_case names with `@DisplayNameGeneration(ReplaceUnderscores.class)`.
- Existing tests pass unchanged, except those this plan names.
- Every commit ends with the session's `Co-Authored-By` line.
- Full build: `./mvnw -B -o -Pci verify -T 3`, with nothing else running. One class: `./mvnw -B -o -pl substrate-core -am test -Dtest='Name*' -Dsurefire.failIfNoSpecifiedTests=false`.

## Review Focus

1. A subscription cancelled while it moves to the key's next reader: nothing is left behind that reads forever (Task 3).
2. `subscribe(snapshot)` while a read of the previous value is still running: the older value never arrives (Task 3).
3. One subscriber whose codec fails or is slow: it alone ends or waits, and it leaves the reader (Tasks 4 and 5).
4. A transformer that decrypts in place: the other subscribers' bytes stay intact (Task 5).
5. A mailbox deleted and created again while an old subscriber hasn't collected its value: a new subscriber waits for the new value (Task 5).

## Decisions the spec leaves open

- **One implementation of the rules for ends, not two.** Copying `JournalReader` would be a smaller change, but the review of pull request 36 showed how easy those rules are to get wrong. The price is touching the journal reader again. Its tests must pass unchanged, and repeated, before anything is built on the result.
- **A subscriber that joins at the same instant as the first** waits until the notifier subscription exists. That closes the gap that pull request 36 lists under "Known and left as is", for all three primitives.
- **`FeederSupport` goes away**, because nothing uses it any more. It is public, so the changelog says so.
- **DynamoDB mailboxes check their TTL** (Task 2). Today `get`, `exists` and `deliver` ignore it, so an expired mailbox stays open until DynamoDB removes the item, typically within a few days. The DynamoDB page documents that as a limitation today. `get` also uses an eventually consistent read, which can miss a mailbox that was just created; with a shared reader, one such read would end all of its subscribers with `Expired`.

## Files

In `substrate-core/src/main/java/org/jwcarman/substrate/core/`:

| File | Responsibility |
|---|---|
| `subscription/ReaderTimings.java` (moved from `journal`, public) | the times, `DEFAULT_POLL_INTERVAL`, `DEFAULT_ERROR_AFTER`, `requirePositive` |
| `subscription/SharedReader.java` (new) | one key: thread, members, passes, ends, outage, notifier subscription |
| `subscription/SharedReaders.java` (new) | at most one reader for each key |
| `subscription/Observed.java` (new) | what one read of a key found |
| `subscription/StateReader.java`, `StateReaders.java` (new) | the newest state of a key, for all of its subscribers |
| `subscription/DecodingHandoff.java` (new) | turns raw state into a value on the caller's thread |
| `journal/JournalReader.java`, `JournalReaders.java` | keep the run, `look`, `seed`; the rest comes from the base |
| `atom/DefaultAtom.java`, `AtomContext.java`, `DefaultAtomFactory.java` | use them |
| `mailbox/DefaultMailbox.java`, `MailboxContext.java`, `DefaultMailboxFactory.java` | use them |
| `subscription/FeederSupport.java` | deleted, with `FeederSupportTest` |

---

### Task 1: Baseline measurements

**Files:** none in the repository. The harness for journals exists in the scratchpad (`load/Load.java`) and gets a sibling for atoms and mailboxes. Results go into the pull request.

- [ ] **Step 1:** Scenarios on Redis and PostgreSQL, about 6 seconds each, counting `read` and `get` calls:

| Scenario | Also measured |
|---|---|
| 1 atom, 1,000 blocking subscribers, idle | threads |
| 1 atom, 1,000 callbacks: idle, and with 2 `set`s a second | delay from `set` to `onNext` |
| 1,000 atoms with one callback each: idle, and 100 of them set once a second | delay |
| 1,000 mailboxes with one blocking subscriber each: idle, then a value delivered to all | delay from `deliver` to `next` |
| Opening 1,000 subscriptions one after another | time, reads |

- [ ] **Step 2:** Run each twice on `main`. The idle read rates must agree within 5%. Keep the table.

### Task 2: DynamoDB mailboxes keep their own time

**Files:** Modify `substrate-dynamodb/.../mailbox/DynamoDbMailboxSpi.java`; test in its integration test.

**Produces:** `get` and `exists` treat an item whose `ttl` has passed as gone, as `DynamoDbAtomSpi.isLive` does, and use `consistentRead(true)`. `deliver` to one throws `MailboxExpiredException`. An item without a `ttl` is live.

- [ ] **Step 1: Failing tests** against DynamoDB Local, which doesn't remove expired items at once: `get_throws_once_the_ttl_has_passed`, `exists_is_false_once_the_ttl_has_passed`, `deliver_throws_once_the_ttl_has_passed`. Each creates a mailbox with a TTL of 1 second and waits until it has passed.
- [ ] **Step 2:** Run, see them fail, implement, see them pass. Existing DynamoDB tests pass unchanged.
- [ ] **Step 3:** Commit: `fix: DynamoDB mailboxes expire on time`.

### Task 3: The shared base, and the reader of a state

Two commits: first the base, with journals on it and nothing else changed; then the state reader.

**Produces:**

```java
public abstract class SharedReader<M extends SharedReader.Member> {
  // For subclasses. "Locked" methods are called with the lock held, the others never.
  protected abstract boolean isReadyLocked();                   // journals: once seeded; states: always
  protected abstract OptionalLong nanosUntilUpkeepLocked(long now);  // journals: trimming; states: empty
  protected abstract void upkeepLocked(long now);
  protected abstract boolean read(long pass);                   // one pass; false once this reader has ended
  protected abstract void giveUpOn(List<M> late);               // members that joined after the pass began
}

public sealed interface Observed<S> {
  record Current<S>(S state) implements Observed<S> {}          // may change
  record Nothing<S>() implements Observed<S> {}                 // exists, but empty: an open mailbox
  record Last<S>(S state) implements Observed<S> {}             // final: deliver, then Completed
  record Gone<S>() implements Observed<S> {}                    // expired or deleted
}

public final class StateReaders<S> {
  public StateReaders(String kind,                              // "atom", "mailbox": thread name and log
      Function<String, Observed<S>> read,
      BiFunction<String, Consumer<Notification>, NotifierSubscription> subscribe,
      Function<S, Object> version,                              // RawAtom::token
      Duration pollInterval, Duration errorAfter);
  StateReaders(..., ReaderTimings timings);                     // for tests

  /** Returns what ends the membership. It may run more than once, and never waits for a read. */
  public Runnable join(String key, Object lastSeen, Handoff<S> handoff);
  int size();
}
```

Threads are named `substrate-atom-reader` and `substrate-mailbox-reader`.

The algorithm that these signatures don't determine:

```
join:    as for journals, and asks for a pass at once, also during an outage. Returns only when the
         reader's notifier subscription exists, whoever creates it. If that failed: Errored.
pass:    passes++ under the lock, then one backend call. Its result goes only to members with
         joinedAt < pass; members that joined during it get a further pass at once.
Current: deliver to each member whose last version differs from this one, and remember it.
Last:    give up the key, deliver, markCompleted.
Gone:    give up the key, wait up to deletionWait for the notice, markExpired.
late:    after Last or Gone, members with joinedAt >= pass MOVE, before the wait for the notice:
           join the key's next reader first, then leave this one, so no deletion notice is missed;
           then, if the subscription was cancelled meanwhile, leave the next one too.
cancel:  mark the subscription as left, then leave its current reader. With the check above,
         one of the two always sees the other.
deleted, failure, last member leaves, reader dies: as for journals, from the base.
```

- [ ] **Step 1: The base.** Failing test first, in `JournalReaderTest`: `a_second_joiner_waits_for_the_notifier_subscription`: the notifier's `subscribeToJournal` is held; the second `join` returns only after it is released. Then extract. `ReaderTimings` moves, so `JournalReaderTest`, `SharedJournalSubscriptionTest` and others that name it get a new import and nothing else.
- [ ] **Step 2:** Run all journal tests, then `JournalReaderTest` and `SharedJournalSubscriptionTest` 10 times. Expected: no failure. Commit: `refactor: what every shared reader has in common`.
- [ ] **Step 3: Failing tests** in `StateReaderTest`, with a source whose reads can be counted, held and made to fail, and `SingleSlotHandoff`s. Short timings; never assert that something took less than a second.

| Test | Asserts |
|---|---|
| `subscribers_of_one_key_share_a_reader` | 50 joins: `size()` 1; at most 12 reads in 10 idle intervals |
| `a_change_costs_one_shared_read` | 50 subscribers, one change with a notice: at most 2 more reads, all get it |
| `an_unchanged_state_is_delivered_once` | 5 intervals: one delivery |
| `the_state_passed_to_join_is_not_delivered` | `lastSeen` is the current version: nothing arrives |
| `a_read_from_before_joining_is_not_delivered` | a read of version 1 is held; version 2 is written; join with `lastSeen` 2; release: version 1 never arrives |
| `joining_during_a_read_starts_another` | poll interval 1 h: the late one still gets the state |
| `a_slow_subscriber_gets_the_newest_state` | three changes before one `poll`: only the third |
| `a_lost_notice_costs_one_interval` | a change without a notice arrives |
| `an_uncollected_state_comes_before_the_end` | change, then expiry: the value, then `Expired` |
| `the_last_state_completes` | `Last`: the value, then `Completed`; `size()` 0 |
| `a_late_subscriber_moves_on_after_an_end` | join while the read that finds `Gone` is held, and the key is created again: the first ends `Expired`, the late one gets the new state. Again for `Last` |
| `cancelling_while_moving_leaves_no_reader` | 2,000 rounds of cancelling against moving: `size()` returns to 0, no notifier subscription is left |
| `a_deletion_while_moving_is_not_an_expiry` | the next reader's subscription is held, the notice comes: `Deleted` |
| `a_deletion_ends_everyone` | `Deleted` for all; a new subscriber gets a new reader |
| `a_short_outage_goes_unnoticed` | a change made during it arrives; one warning |
| `a_long_outage_ends_subscribers_one_by_one` | as for journals |
| `error_after_zero_ends_at_the_first_failure` | `Errored` after one failed read |
| `leaving_last_ends_the_reader` | also during a held read: `size()` 0 at once, the thread ends when the read returns |

- [ ] **Step 4:** Implement. Run `StateReaderTest` 20 times. Expected: PASS every time. Commit: `feat: one reader for the state of a key`.

### Task 4: Values are decoded by whoever asks for them

**Files:** Create `subscription/DecodingHandoff.java`; test `subscription/DecodingHandoffTest.java`.

**Produces:**

```java
public final class DecodingHandoff<S, T> implements Handoff<T> {
  public DecodingHandoff(Handoff<S> raw, Function<S, T> decode, Runnable leave);
}
```

`poll` takes from `raw` and decodes after that, outside every lock. If `decode` throws a `RuntimeException`, it logs at `WARN`, runs `leave`, marks `raw` with the error, and returns `Errored`, also if `raw` has ended otherwise meanwhile. An `Error` goes to the caller. Marks go straight to `raw`. `deliver` throws `UnsupportedOperationException`: states arrive through `raw`.

- [ ] **Step 1: Failing tests:** `decodes_on_the_calling_thread`; `a_failed_decoding_ends_the_subscription_and_leaves`; `a_deletion_is_not_held_up_by_a_slow_decoding` (decoding is held, `markDeleted` returns, the value still comes first, then `Deleted`); `ends_pass_through`.
- [ ] **Step 2:** Implement, run, commit: `feat: decode on the thread that asks for the value`.

### Task 5: Atoms and mailboxes use the shared reader

**Files:** Modify the atom and mailbox classes above and `SubstrateAutoConfiguration`; delete `FeederSupport` and its test; test `subscription/SharedStateSubscriptionTest.java` (new).

**Produces:**

```java
public record AtomContext(AtomSpi spi, PayloadTransformer transformer, Notifier notifier,
    Duration maxTtl, StateReaders<RawAtom> readers, ShutdownCoordinator shutdownCoordinator)
public record MailboxContext(MailboxSpi spi, PayloadTransformer transformer, Notifier notifier,
    StateReaders<byte[]> readers, ShutdownCoordinator shutdownCoordinator)
```

- The shorter constructors of both stay, with default times. Both factories get a constructor with `Duration errorAfter` after `pollInterval`, as `DefaultJournalFactory` has; the others stay.
- Atom: a present value is `Current`, an empty read `Gone`. Mailbox: a value is `Last`, empty is `Nothing`, `MailboxExpiredException` is `Gone`.
- Each decoding works on `value.clone()`.

- [ ] **Step 1: Failing tests** through `DefaultAtom` and `DefaultMailbox`, with the in-memory backends:

| Test | Asserts |
|---|---|
| `blocking_subscribers_of_an_atom_use_one_thread` | 200 of them: 1 thread named `substrate-atom-…` |
| `idle_subscribers_share_reads` | 200 subscribers, 5 intervals: at most 7 reads. Atom and mailbox |
| `a_failing_codec_ends_only_its_own_subscription` | two handles on one atom, one codec throws: `Errored` there, values here; after the other cancels too, `size()` is 0 |
| `a_transformer_that_decrypts_in_place_harms_nobody` | 20 subscribers all get the right value |
| `callbacks_decode_on_their_own_thread` | a codec that is held for one callback subscriber doesn't delay another |
| `every_way_of_leaving_ends_the_reader` | `cancel`, `close`, shutdown, interrupted `next`, `Completed`, `Expired`, `Deleted`, failed decoding: `size()` 0 |
| `cancel_does_not_wait_for_a_read` | the read is held: `next` returns `Cancelled` |
| `a_mailbox_that_is_created_again_starts_afresh` | value delivered, not collected; delete, create: a new subscriber gets `Timeout`, then the new value |
| `a_short_outage_is_a_timeout` | failing reads: `Timeout`, not `Errored`; then the value |

- [ ] **Step 2:** Run, see them fail, implement. `error-after` reaches both factories: extend the tests in `PollIntervalAutoConfigurationTest`.
- [ ] **Step 3: Existing tests that change:** `DefaultMailboxTest.feederThreadExitsAfterSuccessfulPush` looks for a thread name that no longer exists, so it would pass without testing anything: it looks for `substrate-mailbox-reader` instead. `FeederSupportTest` goes; before deleting it, check that each of its cases has a counterpart in `StateReaderTest`, `JournalReaderTest` or a test of `ReaderTimings`. `DeletionNoticeTest` stays unchanged.
- [ ] **Step 4:** Run the core suite. Repeat `StateReaderTest`, `SharedStateSubscriptionTest`, `JournalReaderTest` and `SharedJournalSubscriptionTest` 10 times. Commit: `feat: atom and mailbox subscriptions share one reader per key`.

### Task 6: Measure, document, build

- [ ] **Step 1:** Task 1's scenarios twice on the new code, and the journal scenarios once, on Redis and PostgreSQL. Expected: one atom with 1,000 idle subscribers makes about 1 read a second, with 1 thread if they block. **Stop and tell James** if reads for 1,000 keys with one subscriber each rise by more than 5%, or memory by more than 20%. Report any other rise in memory, delay or opening time before merging.
- [ ] **Step 2:** Documentation: `docs/guides/operating.md` (cost table, outages, log table, step in progress), `docs/concepts/index.md` (threads; notifications), `docs/reference/configuration.md` (`error-after` covers all three), `docs/backends/postgresql.md`, `docs/backends/dynamodb.md`, and the atom and mailbox pages: **decoding runs on the thread that calls `next`**, so a slow codec or transformer can hold it past its timeout, and it sees that thread's transaction and security context.
- [ ] **Step 3:** `CHANGELOG.md`, `[Unreleased]`. Breaking: a failed read no longer ends atom and mailbox subscriptions at once; decoding moves to the caller's thread; `FeederSupport` is gone; `AtomContext` and `MailboxContext` take readers. Changed: shared reads. Fixed: DynamoDB mailboxes; the second joiner.
- [ ] **Step 4:** Full build, `./mvnw -P release compile javadoc:jar -DskipTests`, `mkdocs build --strict`. Commit: `docs: shared readers for atoms and mailboxes`.
- [ ] **Step 5:** Review of the whole branch by someone who hasn't seen the code, on the most capable model, with the Review Focus above and the spec's "What would make this a failure". Fix what it finds, each with a test that failed first. Then push and open the pull request with the table of measurements. Merging needs James's OK.

### Task 7: Keep content out of the logs when decoding fails

Added at James's request while the plan was carried out.

A codec's exception can quote part of what it couldn't read. `JournalFollower` logs it whole, because a failed decoding and a failed read both end in `fail`. Subscribers still get the whole exception.

**Files:** `journal/JournalFollower.java`, `subscription/DecodingHandoff.java`, `atom/DefaultAtom.java`, `mailbox/DefaultMailbox.java`; tests `SharedJournalSubscriptionTest`, `SharedStateSubscriptionTest`, `DecodingHandoffTest`.

- [ ] **Step 1: Failing tests.** For an atom, a journal and a mailbox: when the codec throws, the log has the key and the exception's class, not its message, and `next` returns `Errored` with the exception itself. For a journal: when reads fail for longer than `error-after`, the log still has the message, since the backend's exception is what an operator needs.
- [ ] **Step 2:** `JournalFollower.deliver` catches what `decode` throws, logs the key, the entry's ID and the class, and ends the subscription. `DecodingHandoff` is told what it decodes, such as `atom 'substrate:atom:x'`, for its log line.
- [ ] **Step 3:** Update the log table in `docs/guides/operating.md` and `CHANGELOG.md`. Commit: `fix: no content in the log when decoding fails`.
