# Journal Contract, Step 5: MongoDB

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Journals on MongoDB keep all eleven rules of the journal contract, with or without a replica set.

**Architecture:** One document per journal is its record, and it also holds the newest entries, the *tail*. An append is one update of that document, so the check, the new deadline, the ID and the entry are one atomic step. Every so often an appender moves the tail into a second collection, with one document per entry. Readers take both together.

**Tech Stack:** Java 25, MongoDB 7 in Testcontainers, driver 5.13, Spring Data MongoDB 5.2, JUnit 5.

**Spec:** `docs/superpowers/specs/2026-12-31-journal-contract-design.md` (branch `design/journal-contract`). It planned a transaction for each append, which needs a replica set. This plan replaces that; see "What was tried".

## Global Constraints

- No warning suppressions, no star imports, no fully qualified names in code. New tests use snake_case, `@DisplayNameGeneration(ReplaceUnderscores.class)` and `@Nested`.
- `./mvnw -B -o -Pci verify -T 3` passes at the end of every task. Never `mvn install`.
- No rule of the suite can be skipped or switched off.
- Journals of earlier versions are not read, and never mistaken for new ones.
- Atom and Mailbox on MongoDB stay as they are.

## Review Focus

1. The primary dies during an append and the driver sends it again: the entry is stored once, and its ID comes back (Tasks 1 and 2).
2. An appender stops halfway through moving the tail: nothing is lost, doubled or out of order (Task 1).
3. A journal is deleted while someone reads it: the reader gets `JournalExpiredException`, never entries with a gap (Task 1).
4. The application uses `MongoTransactionManager` and appends inside a transaction that rolls back: the entry stays (Task 1).
5. Large entries: the tail must not push the record past MongoDB's 16 MB for a document (Task 1).

## What was tried

With a throwaway program and MongoDB 7 in Docker on this Mac. 200 bytes an entry, writes confirmed by a majority, appends a second:

| | Standalone | Replica set of one | Replica set of three |
|---|---|---|---|
| Today (an insert, no checks), 1 thread | 2,126 | 2,078 | 1,212 |
| **Record with tail**, 1 thread | 1,377 | 895 | 855 |
| Transaction, 1 thread | not possible | 999 | 721 |
| Today, 8 threads on one journal | 9,906 | 8,197 | 3,757 |
| **Record with tail**, 8 threads on one journal | 6,846 | 4,845 | 2,931 |
| Transaction, 8 threads on one journal | not possible | 1,176 | 714 |

- **Time for one append,** one thread, median: 0.63 ms standalone (0.38 today), 1.04 ms on a replica set of one (0.37), 1.04 ms on three members (0.79).
- **Transactions conflict.** With eight writers on one journal, one append in a hundred took over 76 ms (one member) or 115 ms (three); the slowest took 2.3 s. With the tail the slowest took 21 ms.
- **Reads:** 3,000 entries in 10 to 14 ms; the newest entry, or finding nothing new, in 0.3 ms.
- **Failover:** eight threads appended for 32 s on three members while the primary was killed, and later another stepped down. With the tail, 46,828 entries were stored, each once and under its own ID, and a reader that followed missed none. Twelve of those appends failed in the test program though they were stored: MongoDB answers a repeated update with the whole document and ignores the requested fields, and the program relied on a computed one. So the code must read only stored fields from the answer. This was confirmed by sending an update twice; the failover itself was not run again with the correction.

**The price:** an append takes up to about three times as long as today, which checks nothing. An entry can be at most 14 MB instead of almost 16 MB.

---

### Task 1: `MongoDbJournalSpi` keeps the contract

**Files:**
- Create in `substrate-mongodb/src/main/java/org/jwcarman/substrate/mongodb/journal/`: `JournalRecords.java` (the record's fields, filters and updates), `JournalEntries.java` (the entries collection)
- Rewrite: `MongoDbJournalSpi.java`
- Modify: `MongoDbJournalAutoConfiguration.java` (the constructor), `substrate-mongodb/pom.xml` (`substrate-contract-tests`, test scope), `MongoDbTestContainer.java` (a second container `REPLICA_SET`, started on first use)
- Test: create `MongoDbJournalSpiContractIT`, `MongoDbJournalStorageIT`; delete `MongoDbJournalSpiTest` (it mocks calls that go away); keep of `MongoDbJournalSpiIT` what the suite doesn't cover

**Produces:**

```java
public MongoDbJournalSpi(MongoTemplate mongoTemplate, String prefix, String collectionName);
public void ensureIndexes();
```

**The record,** in `<collectionName>`:

| Field | Content |
|---|---|
| `_id` | the journal's key |
| `token` | a random UUID, the token of the `JournalRef` |
| `last` | the last ID given out |
| `inactivity`, `deadline` | milliseconds; a date, or `null` for none |
| `completed`, `deleted` | booleans |
| `tail`, `bytes` | the newest entries (`n`, `time`, `expires`, `data`), and the size of their data |

**An entry,** in `<collectionName>_entries`: `_id` is `{j: token, n: id}`, then `time`, `expires`, `data`.

**Rules for the code:**

- **Time** is always the server's `$$NOW`.
- **Database:** use `getMongoDatabaseFactory().getMongoDatabase()`, which doesn't join the caller's transaction; `MongoTemplate`'s own methods do. Write concern and read concern `majority`, reads from the primary, whatever the application configured.
- **IDs:** `last` starts at the larger of the time in ms times 1,000,000, and `last` of the record being replaced. An entry's ID is `last + 1`.
- **Create:** insert the record. If the key is taken by a dead journal, first add a *leftover* document for its token (`_id` `{leftover: token}`, `since`), then replace the record on the condition that it still has that token and is dead. If it is live, or another creator won, throw `JournalAlreadyExistsException`.
- **Append:** one `findOneAndUpdate` with an aggregation pipeline, filtered by key, token, live, not completed, and `bytes` at most 1 MB. Without a match, read the record: gone, completed, or a full tail. A full tail is moved first, then the append is tried again.
- **Moving the tail:** whoever's append brings it to 64 entries, or to every 16 more, moves it. Insert the entries, ignoring those already there, then take them out of the record. In that order an entry is always in one place at least. Expired entries are only taken out. A failure here isn't the appender's: log it, and a later append tries again.
- **Read:** the record first, with only the tail entries after the position. If older ones are needed, read the entries collection up to the tail's first ID, then look at the record again: a delete marks the record before it removes entries, so if the journal still lives, nothing was missing. A page is up to 1,000 entries or 1 MB, and at least one entry.
- **Delete:** mark the record `deleted` and empty its tail, then remove the entries.
- **Sweep:** remove the entries of dead journals and leftovers, and mark them as swept. An hour later remove the entries again, for an appender that was still moving them, and then the record or leftover, if its token is still the same. Each record or leftover counts as one.
- **Indexes:** `deadline` and `since` for the sweep, and a TTL index on the entries' `expires`. Reads never rely on MongoDB having removed anything.

- [ ] **Step 1: Failing tests.** `MongoDbJournalSpiContractIT` has two nested classes that extend `JournalSpiContract`, one on a standalone server and one on a replica set. `MongoDbJournalStorageIT`:

| Test | Asserts |
|---|---|
| `a_tail_moved_halfway_is_read_once` | entries copied but not taken out: `readAfter` and `readLast` return each once, in order; the next move finishes it |
| `two_appenders_can_move_the_same_tail` | both moves run at once: each entry stored once |
| `a_failed_move_does_not_fail_the_append` | the entries collection refuses the insert: `append` returns its ID, and the entry is read |
| `a_deleted_journal_is_never_read_with_a_gap` | 2,000 entries, a reader and a delete at once, 50 times: each read is without gaps or throws `JournalExpiredException` |
| `an_append_survives_the_callers_rollback` | on the replica set, with `MongoTransactionManager`: the entry is there after the rollback |
| `an_append_sent_twice_is_stored_once` | the same update with the same transaction number, twice: one entry, the same ID |
| `many_large_entries_fit` | 40 entries of 1 MB, then one of 14 MB: all are read |
| `a_page_holds_at_most_a_megabyte` | 20 entries of 300 kB: `readAfter` returns 3 or 4, repeated reads all 20 |
| `a_name_used_again_leaves_nothing_behind` | an expired journal with 200 entries, its name created again, swept: the old entries are gone, the new ones are there |
| `entries_moved_after_a_delete_are_removed` | entries inserted for a deleted journal: gone after the second sweep, with its hour set back in the database |
| `documents_of_an_earlier_version_are_ignored` | old documents in the same collection: not found, not read, not swept |

- [ ] **Step 2:** Run them against today's code. Expected: most of the suite fails. Note which in the ledger.
- [ ] **Step 3:** Implement. Repeat the suite's rules 5 and 7 for a minute on both servers without a failure.
- [ ] **Step 4:** Measure appends through the SPI, one thread and eight. **Stop and tell James** if one is more than a third slower than in the table above. Commit: `feat!: MongoDB keeps the journal contract`.

### Task 2: With three members, and without MongoDB

**Files:** Create `MongoDbJournalSubscriberContractIT` (extends `JournalSubscriberContract`), `MongoDbJournalNodesIT`.

The three members run in one container on ports that are the same inside and outside, so that the driver reaches them under the names they give.

- [ ] **Step 1: Tests:** the subscriber suite, and in `MongoDbJournalNodesIT`:

| Test | Asserts |
|---|---|
| `nothing_is_lost_when_the_primary_dies` | eight threads append, a reader follows, the primary is killed: every confirmed entry is there once under its ID, the reader missed none, and no append fails with anything but a MongoDB or Spring data exception |
| `a_journal_is_the_same_on_the_new_primary` | the entries, the completion and the deadline are as before |
| `a_stopped_server_is_an_error` | each operation throws within the client's timeouts, none returns an empty result |

- [ ] **Step 2:** Repeat the first test ten times. Commit: `test: MongoDB journals when the primary dies`.

### Task 3: Configuration and docs

**Files:** Modify `MongoDbProperties`, `MongoDbJournalAutoConfiguration`, `substrate-mongodb-defaults.properties` and their tests; `docs/backends/mongodb.md`, `docs/backends/index.md`, `docs/primitives/journal.md`, `docs/concepts/index.md`, `docs/guides/operating.md`, `docs/reference/configuration.md`, `JournalSpi`'s Javadoc; `CHANGELOG.md`.

- [ ] **Step 1:** Settings under `substrate.mongodb.journal`, with a test for each:

| Setting | Change |
|---|---|
| `ttl` | gone; startup fails if it is set, and says why |
| `collection-name` | the default becomes `substrate_journals`; the entries go to the same name with `_entries` |

- [ ] **Step 2:** The MongoDB page: how journals are stored; that a standalone server works, and that only a replica set keeps journals when a server is lost; MongoDB 4.2 as the oldest version by its features, 7 as the tested one; the largest entry; that journals have no length limit; that the sweeper must run, or dead journals stay in the database; that during a network split a reader on the old primary can briefly see a journal as expired. The other pages: MongoDB moves to the backends that keep everything.
- [ ] **Step 3:** Changelog, breaking: journals of earlier versions can't be read, and old and new nodes must not run side by side; the collection `substrate_journal` can be dropped; the settings and the constructor; permission to create indexes on two collections.
- [ ] **Step 4:** In the spec, correct MongoDB's row and close open question 2: no replica set needed.
- [ ] **Step 5:** Full build, Javadoc release build, strict docs build. Commit: `docs: journals on MongoDB`.
- [ ] **Step 6:** Review by someone who hasn't seen the code, on the most capable model (Fable), with the Review Focus above. Fix what it finds, each with a test that failed first. Open the pull request. Merging needs James's OK.
