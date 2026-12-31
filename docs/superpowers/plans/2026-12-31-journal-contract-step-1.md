# Journal Contract, Step 1: Core, In-Memory and PostgreSQL

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** State the journal contract as a test suite, and have core, the in-memory backend and PostgreSQL keep it.

**Architecture:** Every journal gets a token at `create`. Handles, shared readers, notices and every `JournalSpi` call go by key and token (`JournalRef`), so nothing can mistake a new journal for an old one with the same name. A suite in an unpublished module states the rules, and each backend's integration test extends it.

**Tech Stack:** Java 25, JUnit 5, AssertJ, Awaitility, Spring JDBC, Liquibase through migratory, Testcontainers.

**Spec:** `docs/superpowers/specs/2026-12-31-journal-contract-design.md`

## Global Constraints

- No warning suppressions, no star imports, no fully qualified names in code. New tests use snake_case, `@DisplayNameGeneration(ReplaceUnderscores.class)` and `@Nested`.
- `./mvnw -B -o -Pci verify -T 3` passes at the end of every task. Never `mvn install`.
- Released Liquibase changesets are never edited. A change is a new file, included at the end, and only adds.
- The suite takes about a minute at most on each backend. It waits on conditions, not for fixed times.
- Redis, NATS, Hazelcast, MongoDB, DynamoDB and Cassandra keep behaving as they do now. Their steps come later.
- No rule of the suite can be skipped or switched off by a backend.

## Review Focus

1. A deletion notice for an old journal that arrives after a new one with its name has subscribers: they go on (Task 2).
2. `append` inside a caller's transaction that also created the journal, and one that then rolls back (Task 5).
3. A sweep, `delete` or `complete` at the same moment as `create` or `append` for the same name (Tasks 4 and 5).
4. Every connection of the pool held by callers that are in a transaction and append: they wait for the pool's timeout and throw, rather than hang forever (Task 5; documented).
5. Journals that were written to PostgreSQL before the upgrade: still readable, and appendable (Task 5).

---

### Task 1: The unpublished module and `JournalRef`

**Files:** Create `substrate-contract-tests/pom.xml`; `substrate-core/.../core/journal/JournalRef.java` and its test. Modify `pom.xml` (module).

**Produces:**

```java
/** One journal: the name's key, and the token that tells this journal from others with that name. */
public record JournalRef(String key, String token) {
  /** For backends that can't tell journals with one key apart yet. */
  public static JournalRef untold(String key);        // token ""
  /** The key that notices and shared readers of this journal go by. */
  public String channel();                             // key if the token is "", else key + '#' + token
}
```

- [ ] **Step 1:** Tests: two refs with one key and different tokens have different channels; `untold` has the bare key as its channel, so today's behaviour stays for the other backends; a null key or token is refused.
- [ ] **Step 2:** The module holds its classes in `src/main/java`, depends on `substrate-core`, JUnit, AssertJ and Awaitility, and sets `skipPublishing`, `cyclonedx.skip` and `maven.deploy.skip`. It is not in `substrate-bom`. Check with `./mvnw -P release -DskipTests -Dgpg.skip verify` that no artifact of it is staged.
- [ ] **Step 3:** Commit: `feat: a reference that tells journals with one name apart`.

### Task 2: Core goes by `JournalRef`

**Files:** Modify `JournalSpi`, `AbstractJournalSpi`, `DefaultJournal`, `DefaultJournalFactory`, `JournalFollower`, `JournalReader`, `JournalReaders`, `JournalReads`, `JournalRun`, `InMemoryJournalSpi`, the seven backends' `*JournalSpi`, and their tests.

**Produces:**

```java
JournalRef create(String key, Duration inactivityTtl);      // no default in AbstractJournalSpi any more
Optional<JournalRef> find(String key);                       // replaces exists
String append(JournalRef journal, byte[] data, Duration entryTtl);
List<RawJournalEntry> readAfter(JournalRef journal, String afterId);
List<RawJournalEntry> readLast(JournalRef journal, int count);
void complete(JournalRef journal, Duration retentionTtl);
boolean isComplete(JournalRef journal);
boolean delete(JournalRef journal);                          // whether this call removed it
Comparator<String> idOrder();                                // no longer Optional
```

- Core subscribes and notifies with `journal.channel()`. `DefaultJournal.delete` notifies only if the SPI returned true, or a second `delete` could end nobody but still cost a notice.
- A `connect` handle keeps the ref it found. Until it has found one, every operation but `delete` throws `JournalNotFoundException`; `delete` does nothing.
- The other six backends return `JournalRef.untold(key)`, implement `find` with today's `exists`, and `delete` returns true.
- The branches in `DefaultJournal` and `JournalReader` for a backend without an order go away.

- [ ] **Step 1: Failing tests** in `DefaultJournalTest` and `SharedJournalSubscriptionTest`, with `ControlledJournalSpi` handing out tokens:

| Test | Asserts |
|---|---|
| `an_old_handle_does_not_touch_the_new_journal` | delete, create again: `append`, `complete` and `subscribe` on the old handle throw `JournalExpiredException`; its `delete` leaves the new journal alone |
| `an_old_subscription_ends_when_the_name_is_used_again` | the deletion notice is dropped: it ends with `Expired`, and never gets an entry of the new journal |
| `a_late_deletion_notice_spares_the_new_journal` | notice for the old channel after the new journal has a subscriber: `Timeout`, then the next entry |
| `old_and_new_subscribers_have_readers_of_their_own` | `readers.size()` is 2 while both live |
| `a_connected_handle_finds_a_journal_created_later` | first operation throws `JournalNotFoundException`; after `create`, the same handle works |

- [ ] **Step 2:** Change the interface, core and the backends together, since nothing compiles in between. Existing tests change only in how they name a journal.
- [ ] **Step 3:** Repeat `JournalReaderTest` and `SharedJournalSubscriptionTest` 10 times. Commit: `feat: handles and subscriptions belong to one journal, not to its name`.

### Task 3: The suite

**Files:** Create `substrate-contract-tests/src/main/java/org/jwcarman/substrate/contract/JournalSpiContract.java`, `JournalContract.java` (through the public API).

**Produces:** `protected abstract JournalSpi spi()`, called once per test for an SPI on a clean or uniquely prefixed store; `JournalContract` also needs `protected abstract NotifierSpi notifier()`.

One nested class for each rule, by its number and name in the spec. At least:

| Rule | Tests |
|---|---|
| 1 Create | taken while live; taken while completed and retained; free at once when expired, when deleted; the new journal shows no old entry or completion; 8 threads create one name: 1 wins |
| 2 Inactivity | expires without appends; an append starts the time again |
| 3 Entry TTL | an expired entry is not read, its neighbours are; a short one doesn't shorten a long one; `ZERO` lives as long as the journal |
| 4 Complete | the retention replaces the deadline; `ZERO` keeps it; completing again counts from the latest call; on an expired journal it throws |
| 5 Append or complete | 8 appenders and one `complete`: every ID that was returned is read, every other append threw `JournalCompletedException` |
| 6 Expired or gone | every operation throws `JournalExpiredException`: after the deadline, after `sweep`, after `delete`; `delete` twice; an old ref after the name is used again |
| 7 Order | 8 appenders and a reader that follows: it gets every entry once, in ID order |
| 8 IDs | a name used again continues higher; malformed IDs are refused by `idOrder`; reading after an ID whose entry has expired |
| 9 Failures | nothing here: a broken server is each backend's own test |
| Sizes | an empty journal; 2,500 entries; more than 1 MB; everything from the start |

- [ ] **Step 1:** Write the suite, and `InMemoryJournalContractTest` in the module's `src/test/java`. Run it. Expected failures in memory: rules 1 (concurrent), 4 (again), 6 (after `sweep` and after five minutes) and 7. Note any other in the ledger.
- [ ] **Step 2:** Commit it together with Task 4, so that no commit has a failing test.

### Task 4: The in-memory backend keeps it

**Files:** Modify `InMemoryJournalSpi` and its test.

- Everything about one journal happens inside the map's `compute`: replacing a dead journal, taking the ID, adding the entry, renewing the deadline. IDs come from one counter for the whole store, so they grow for a name that is used again.
- The record holds the token. Tombstones go: an operation whose ref isn't the live record throws `JournalExpiredException`, however long ago the journal ended.
- Completing again counts the retention from that call.

- [ ] **Step 1:** Make the suite pass. Repeat rules 1, 5 and 7 for a minute without a failure.
- [ ] **Step 2:** Commit: `feat: one contract for journals, kept by the in-memory backend`.

### Task 5: PostgreSQL keeps it

**Files:** Create `db/changes/0002-journal-token.xml` (include it at the end), `PostgresJournalContractIT`. Modify `PostgresJournalSpi`, `PostgresSchemaMigrationIT`, its other tests.

- `substrate_journal.token VARCHAR(64) NOT NULL DEFAULT ''`. Existing journals keep the empty token and stay usable.
- Every write takes a connection of its own from the `DataSource`, runs one transaction, commits and returns it, whatever the caller's thread has open. The constructor stays as it is.
  - `append`: the `UPDATE` with key, token and live check locks the row; the insert takes its ID after that.
  - `create`: the upsert and the deletion of old entries. `delete` and `sweep`: the record first, then the entries, in one transaction, so that a `create` of the same name waits.
- Reads check the token and the deadline in the same statement that reads the entries, so that they can't mix two journals. No live record: `JournalExpiredException`.
- Deadlines are computed from the database's clock, not the node's.

- [ ] **Step 1: Failing tests:** the suite, and in `PostgresJournalSpiIT`:

| Test | Asserts |
|---|---|
| `a_rolled_back_caller_does_not_take_its_entry_along` | append in a `TransactionTemplate` that rolls back: the entry is readable |
| `create_and_append_work_in_one_caller_transaction` | both succeed before the caller commits |
| `a_slow_caller_does_not_block_other_appenders` | a transaction that appended stays open: another append returns within a second |
| `a_journal_created_during_a_sweep_keeps_its_entries` | the sweep is held after it removed the record: a `create` waits, and its first entry survives |
| `a_journal_from_before_the_upgrade_still_works` | rows inserted with the old schema, then migrated: found, read, appended to |
| `an_exhausted_pool_fails_in_time` | a pool of 1 with a one-second timeout, append in a transaction: it throws, and the pool works afterwards |

- [ ] **Step 2:** Make them pass. Measure 10,000 appends from one thread and from eight on one journal, before and after. **Stop and tell James** if one thread takes more than twice as long.
- [ ] **Step 3:** Commit: `feat: PostgreSQL keeps the journal contract`.

### Task 6: Say so

**Files:** Modify the Javadoc of `Journal`, `JournalFactory`, `JournalSpi`, `Sweepable`; `docs/primitives/journal.md`, `docs/backends/postgresql.md`, `docs/concepts/index.md`, `docs/reference/exceptions.md`; `CHANGELOG.md`; `CLAUDE.md` is James's and stays.

- [ ] **Step 1:** `JournalSpi` states the eleven rules, `Journal` what they mean for a caller. The docs table stays, corrected for the two backends that now keep everything. The PostgreSQL page says that journal writes don't roll back with the caller and need a second connection, so the pool must be larger than the number of callers that append inside a transaction.
- [ ] **Step 2:** Changelog, breaking: `JournalSpi`'s signatures; old handles and subscriptions after a name is used again; a swept or deleted journal throws instead of reading as empty; journal writes on PostgreSQL don't take part in the caller's transaction. Fixed: a journal created during a sweep lost entries.
- [ ] **Step 3:** Full build, Javadoc release build, strict docs build. Commit: `docs: the journal contract`.
- [ ] **Step 4:** Review by someone who hasn't seen the code, on the most capable model, with the Review Focus above. Fix what it finds, each with a test that failed first. Open the pull request. Merging needs James's OK.
