# Journal Contract, Step 6: DynamoDB

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Journals on DynamoDB keep all eleven rules of the journal contract, and an append costs no more than today.

**Architecture:** Each journal is a chain of items with consecutive numbers. An append is one conditional write that claims the next number. Completing and deleting a journal claim a number too, so they take turns with appends. Every item carries the journal's state as of then, so the newest item *is* the journal's record. A separate item for each name points to the chain that has the name now.

**Tech Stack:** Java 25, AWS SDK v2, LocalStack 3.8 in Testcontainers, JUnit 5.

**Spec:** `docs/superpowers/specs/2026-12-31-journal-contract-design.md`. It planned a transaction (`TransactWriteItems`) for each append. This plan replaces that; see "What was tried".

## Global Constraints

- No warning suppressions, no star imports, no fully qualified names in code. New tests use snake_case, `@DisplayNameGeneration(ReplaceUnderscores.class)` and `@Nested`.
- `./mvnw -B -o -Pci verify -T 3` passes at the end of every task. Never `mvn install`.
- No rule of the suite can be skipped or switched off.
- Journals of earlier versions are not read, and never mistaken for new ones.
- Atom and Mailbox on DynamoDB stay as they are.
- DynamoDB has no clock to ask, so deadlines go by the nodes' clocks. The docs say that these must agree to within a second.

## Review Focus

1. The answer to an append is lost and the SDK sends it again: one entry, and its ID comes back (Task 1).
2. A reader pages while others append: DynamoDB doesn't promise a consistent picture across a query, so a number may be missing in the middle of a page although its entry exists. The reader never skips it (Task 1).
3. A node that hasn't used a journal for hours appends after it was deleted and cleaned up: it gets `JournalExpiredException`, and no orphan is stored (Task 1).
4. A journal without any TTL is deleted, or completed with a retention: it still gets cleaned up (Task 2).
5. A batch delete is throttled and leaves items behind: they are tried again (Task 2).

## What was tried

With a throwaway program against LocalStack on this Mac, 200 bytes an entry, and 4 ms added to each call for the network. **Speeds say little about AWS; the write units and the lost races are what counts.**

| | Write units an append | 10 kB entry | One thread | 8 threads, one node | 4 nodes with 2 threads each |
|---|---|---|---|---|---|
| Today (a put, no checks) | 1 | 10 | 122/s | 614/s | 630/s |
| **Chain** | 1 | 10 | 129/s | 127/s | 107/s, 3.0 tries lost an append |
| Transaction | 4 | 44 | 142/s | 141/s | 121/s, 1.4 tries lost an append |

- No number was given out twice in any run.
- **Waiting:** with four nodes on one journal, one append in a hundred took over 0.56 s with the chain and 1.3 s with the transaction. The slowest took 0.7 s and 3.2 s.
- **Lost answer:** the connection was cut after DynamoDB had stored the item. The SDK sent it again, was refused, and the refusal contained the item with the sender's own mark. So the append knows that it succeeded.
- **Largest entry:** 409,500 bytes were accepted, 410,000 refused.
- An index on "look again at" returned only what was due.

**The price:** appends to *one* journal take turns. At 4 to 8 ms a call that is some 120 to 250 a second for each journal, however many threads there are. Different journals don't wait for each other. Lost tries are billed as writes, so several nodes writing to one journal pay more.

**Not tried:** a real AWS account, and throttling.

## Layout

One table, default name `substrate_journals`, with partition key `p` (string) and sort key `n` (number).

| Item | `p` | `n` | Other attributes |
|---|---|---|---|
| Name | the journal's key | 0 | `token`, `start`, `inactivity`, `shard`, `due`, `swept` |
| Link of a chain | `entries:` + token | its ID | `kind`, `mark`, `time`, `deadline`, `inactivity`, `expires`, `data`, `ttl` |
| Leftover of a replaced journal | `leftover:` + token | 0 | `token`, `shard`, `due`, `swept` |

- `kind` is `created`, `entry`, `completed` or `gone`. Only entries are shown to readers.
- `mark` is a random UUID for each append, which tells a writer's own item from another's.
- `deadline` and `expires` are milliseconds, and absent for none. `ttl` is for DynamoDB's own TTL: the later of the two plus an hour, in seconds, and absent if either is.
- The index `due` has partition key `shard` (0 to 3, from the token) and sort key `due`, keys only.

---

### Task 1: `DynamoDbJournalSpi` keeps the contract

**Files:**
- Create in `substrate-dynamodb/src/main/java/org/jwcarman/substrate/dynamodb/journal/`: `JournalTable.java` (attributes, table, requests), `JournalChain.java` (claiming numbers, the remembered ends), `JournalNames.java` (create, find, leftovers)
- Rewrite: `DynamoDbJournalSpi.java`
- Modify: `substrate-dynamodb/pom.xml` (`substrate-contract-tests`, test scope), `DynamoDbTestContainer.java` (`withStartupAttempts(3)`)
- Test: create `DynamoDbJournalSpiContractIT`, `DynamoDbJournalStorageIT`; delete `DynamoDbJournalSpiTest`; keep of `DynamoDbJournalSpiIT` what the suite doesn't cover

**Produces:**

```java
public DynamoDbJournalSpi(DynamoDbClient client, String prefix, String tableName);
public void createTable();
```

**Rules for the code:**

- **Claim:** `PutItem` of number `last + 1` with `attribute_not_exists(p)` and `returnValuesOnConditionCheckFailure(ALL_OLD)`. Refused with the own `mark`: it succeeded. Refused with another: that item is the new end to go on from, after checking its `kind` and `deadline`.
- **Remembered ends:** a node remembers the end of each journal it used, for 10 seconds by `System.nanoTime()`, for at most 10,000 journals. Otherwise it reads the newest item (strongly consistent, descending, limit 1). Ends are safe to remember because a claim fails if anything came after. That holds only while the last item of an ended journal exists, so it stays for an hour.
- Appends of one node to one journal take turns on a lock for that journal, so that they don't compete with each other.
- **Create:** put the name item if the name is free, then claim number `start` with a `created` item. `start` is the current time in milliseconds times 1,000,000, or the old journal's last number if that is higher. If the name is taken: live means `JournalAlreadyExistsException`; dead means claim `gone` on the old chain, write its leftover, and replace the name item if it still has the old token. If number `start` is already taken by a `gone`, another creator has won.
- **Read after:** a strongly consistent query from `afterId`, at most 1,000 items or DynamoDB's 1 MB. If nothing came back, the remembered end decides whether the journal still lives. If the page reaches the end, its last item decides. Otherwise the newest item is read afterwards.
- **Missing numbers:** numbers in a chain have no gaps when written. If one is missing in a page, query once more from there, strongly consistent: what was only late is there now, and what is still missing was removed. Then check that the journal still lives.
- **Read last:** the same, descending, until there are enough entries.
- Every write, a `created` item apart, comes after a check of the newest item's `kind` and `deadline`.

- [ ] **Step 1:** `DynamoDbJournalSpiContractIT extends JournalSpiContract`. Run it. Expected: most tests fail.
- [ ] **Step 2:** `DynamoDbJournalStorageIT`, with an SDK interceptor where a request has to fail or wait:

| Test | Asserts |
|---|---|
| `an_append_whose_answer_is_lost_is_stored_once` | one entry, and the returned ID is its ID |
| `a_create_whose_answer_is_lost_succeeds` | no `JournalAlreadyExistsException` |
| `nodes_that_append_at_once_lose_nothing` | 4 SPIs, 2 threads each: consecutive IDs, all there |
| `an_entry_that_appears_late_is_not_skipped` | one item is left out of the first query's answer; the reader returns all entries |
| `a_node_that_remembers_an_old_end_notices_the_end_of_the_journal` | deleted by another node: append and read throw |
| `a_forgotten_journal_takes_no_more_entries` | deleted, swept twice an hour apart: append throws, no item is left |
| `two_creators_of_a_dead_journals_name` | 20 rounds: exactly one wins, and its journal works |
| `a_delete_during_a_read_never_shows_a_gap` | a delete between two pages: the next one throws |
| `large_entries_fit` | 400,000 bytes, and a page of more than 1 MB |
| `an_entry_that_is_too_large_is_an_error` | 410,000 bytes: throws, and the journal still works |
| `an_idle_read_costs_one_query` | counted by the interceptor |
| `a_stopped_server_is_an_error` | each operation throws |

- [ ] **Step 3:** Implement. Both classes pass. Then break the code on purpose in a copy, once for each rule above, and see that a test fails.
- [ ] **Step 4:** Repeat the contract's rules 5 and 7 for a minute. Measure the write units of 1,000 appends through the SPI: stop and tell James if it is more than 1,010.
- [ ] **Step 5:** Commit: `feat!: DynamoDB keeps the journal contract`.

### Task 2: Cleaning up

**Files:** Create `JournalSweep.java`; modify `DynamoDbJournalSpi.java`; test in `DynamoDbJournalSweepIT`.

- `sweep(max)` asks the index, shard by shard, for what is due.
  - **Alive:** set `due` to its deadline, but at least five minutes ahead.
  - **Dead:** claim `gone`, delete all items before it, set `due` to an hour from now and `swept`.
  - **Swept and due:** delete what is left of the chain, then the name or leftover item if it still has the same token.
- A journal without a deadline has no `due`. `complete` and `delete` set it *before* they claim their number, so a crash in between only causes a needless look.
- `delete` removes the items itself and leaves the last one to the sweep.
- Deletes go in batches of 25. Unprocessed ones are tried again with growing pauses, and after ten tries it throws.

- [ ] **Step 1:** Tests: `a_dead_journal_is_removed_an_hour_after_its_end`, `a_live_journal_is_looked_at_again_later`, `a_journal_without_ttls_goes_once_it_is_deleted`, `a_completed_journal_goes_after_its_retention`, `the_leftover_of_a_reused_name_goes`, `unprocessed_deletes_are_tried_again`, `no_more_are_swept_than_asked_for`, `two_nodes_can_sweep_at_once`. See them fail.
- [ ] **Step 2:** Implement. They pass, and so does the whole suite. Commit: `feat: clean up ended journals on DynamoDB`.

### Task 3: Configuration, docs and the subscriber suite

**Files:** `DynamoDbProperties`, `DynamoDbJournalAutoConfiguration`, `substrate-dynamodb-defaults.properties` and their tests; `DynamoDbJournalSubscriberContractIT`; `docs/backends/dynamodb.md`, `docs/backends/index.md`, `docs/primitives/journal.md`, `docs/concepts/index.md`, `docs/guides/getting-started.md`, `docs/guides/operating.md`, `docs/guides/encryption.md`, `llms.txt`, `context7.json`, the Javadoc of `JournalSpi` and `Sweepable`; `CHANGELOG.md`; the spec.

- [ ] **Step 1:** Settings under `substrate.dynamodb.journal`, with a test for each:

| Setting | Change |
|---|---|
| `ttl` | gone; startup fails if it is set, and says why |
| `table-name` | the default becomes `substrate_journals` |
| `auto-create-table` | the table is created with on-demand capacity, and startup waits until it is ready |

  Startup fails with an explanation if the table has other keys or lacks the index. If the application isn't allowed to describe the table, it logs a warning and starts.
- [ ] **Step 2:** `DynamoDbJournalSubscriberContractIT`.
- [ ] **Step 3:** Docs: how journals are stored; the command that creates the table and its index by hand; the permissions, including `Query` on the index; DynamoDB's TTL on `ttl` is optional for journals, and saves the sweep's deletes; the sweeper must run; what an append, an idle second and a delete cost; the turns on one journal; 400 kB as the largest entry; clocks. DynamoDB moves to the backends that keep everything.
- [ ] **Step 4:** Changelog, breaking: journals of earlier versions can't be read, and old and new nodes must not run side by side; the old table can be dropped; the settings; the new permissions. In the spec, correct DynamoDB's row.
- [ ] **Step 5:** Full build, Javadoc release build, strict docs build. Commit: `docs: journals on DynamoDB`.
- [ ] **Step 6:** Review by someone who hasn't seen the code, on the most capable model (Fable), with the Review Focus above. Fix what it finds, each with a test that failed first. Open the pull request. Merging needs James's OK.

## For James to decide

- **On-demand capacity** for the table that Substrate creates, instead of 5 units. With 5, a journal slows down after 5 appends a second, and the index would need units of its own. On-demand costs nothing when idle, but has no upper limit on the bill. The plan assumes on-demand.
