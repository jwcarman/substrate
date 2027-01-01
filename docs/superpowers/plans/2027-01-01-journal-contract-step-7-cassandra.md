# Journal Contract, Step 7: Cassandra

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Journals on Cassandra keep all eleven rules of the journal contract. Cassandra is the last backend that doesn't.

**Architecture:** A journal is one partition: a state row and a row for each entry. Create, append, complete and delete are each one conditional batch (a lightweight transaction) in that partition, which goes through only if the state is still the one last read. Cassandra's own TTLs remove nearly everything. Only entries without a TTL need the sweeper, which finds them through a small second table.

**Tech Stack:** Java 25, Cassandra Java driver 4.19, Cassandra 4.1 in Testcontainers, JUnit 5.

**Spec:** `docs/superpowers/specs/2026-12-31-journal-contract-design.md`. It planned static columns for the state. This plan uses a row instead; see "What was tried".

## Global Constraints

- No warning suppressions, no star imports, no fully qualified names in code. New tests use snake_case, `@DisplayNameGeneration(ReplaceUnderscores.class)` and `@Nested`.
- `./mvnw -B -o -Pci verify -T 3` passes at the end of every task. Never `mvn install`.
- No rule of the suite can be skipped or switched off.
- Journals of earlier versions are not read, and never mistaken for new ones.
- Atoms on Cassandra stay as they are.
- Deadlines go by the nodes' clocks. The docs say that these must agree to within a second.

## Review Focus

1. An append times out, and Cassandra stores it later: one entry, and its ID comes back (Task 1).
2. Several nodes write to one journal: nothing is lost, and no one waits for many seconds (Task 1).
3. A journal goes on for weeks and its entries expire: reading it from the start still works (Task 1).
4. The application's driver is set to `LOCAL_ONE`, Spring's default: reads and writes still use a quorum (Task 1).
5. A name is used again while the sweeper removes what its earlier journal left (Task 2).

## What was tried

With throwaway programs against Cassandra 4.1 in Docker on this Mac, 200 bytes an entry, a few seconds a run. **The speeds vary by a factor of two between runs, and say little about other machines.**

One journal, three nodes with three copies:

| | One process, 8 threads | 4 processes with 2 threads each | Longest wait |
|---|---|---|---|
| Today (plain inserts, no checks) | 7,470/s | 7,110/s | 0.1 s |
| Conditional batch | 605/s | 198/s | 6.0 s |
| **Conditional batch, fair queue, pauses after a lost try** | 340/s | 407/s | 0.8 s |
| The same with Cassandra's `paxos_variant: v2` | 297 and 700/s | 674 and 884/s | 2.3 s |

- **Nothing lost:** in all ten runs with competing writers, one of them with a node killed for 6 of 16 seconds, every confirmed entry was there, none twice, and a reader that kept up saw exactly what was stored, in order.
- **Timeouts are normal** with competing writers, and say nothing about the outcome. Each was settled by trying the same step again and looking for the writer's own mark.
- **Static columns don't work.** With 120,000 expired entries in the partition, reading only the static part failed, because Cassandra scans past the entries and gives up at 100,000. A state row was read in 6 ms.
- **Reading from the start past those entries fails too**, until the table's grace period (10 days) is over. So IDs contain the time, and a reader starts where entries can still be alive.
- **Finding ended journals by going through the table fails** for the same reason, so the sweeper needs its own list.
- A deletion of a range works inside a conditional batch. Entries of 16,300 kB were accepted, 17,000 kB refused.
- **TTLs** that end after 2038-01-19, or are longer than 20 years, are refused.

**The price:** appends to *one* journal take turns, some 300 to 900 a second here. Different journals don't wait for each other. Each append takes four exchanges between Cassandra's nodes instead of one, or two with `paxos_variant: v2`.

**Not tried:** several data centers, Cassandra 5, and days of load.

## Layout

**`substrate_journals`**, primary key `(key, n)`, `key` text and `n` bigint:

| Row | `n` | Other columns |
|---|---|---|
| State | 0 | `kind`, `mark`, `start`, `last`, `deadline`, `inactivity`, `longest`, `listed` |
| Entry | its ID | `mark`, `time`, `expires`, `data` |

- `kind` is `live`, `completed` or `gone`. `mark` is a random UUID, new with each change. The mark of an entry is that of the change which added it.
- `longest` is the longest TTL of any entry so far, and -1 once one had none. `listed` says whether the journal is in the second table.
- Times are in milliseconds; 0 means none.
- The state row has a TTL of an hour more than the journal has left, and `gone` has one hour. An entry has a minute more than its own. Without an end, or with one that Cassandra refuses, there is no TTL.

**`substrate_journals_cleanup`**, primary key `(shard, key, start)`, 16 shards, grace period one hour: the journals that have rows without a TTL.

---

### Task 1: `CassandraJournalSpi` keeps the contract

**Files:**
- Create in `substrate-cassandra/src/main/java/org/jwcarman/substrate/cassandra/journal/`: `JournalState.java` (record of the state row), `JournalStatements.java` (tables, prepared statements, consistency), `JournalWriter.java` (the conditional changes)
- Rewrite: `CassandraJournalSpi.java`. Delete: `TimeUuidOrder.java`
- Modify: `substrate-cassandra/pom.xml` (`substrate-contract-tests`, test scope), `CassandraTestContainer.java` (`withStartupAttempts(3)`)
- Test: create `CassandraJournalSpiContractIT`, `CassandraJournalStorageIT`; delete `CassandraJournalSpiTest`; keep of `CassandraJournalSpiIT` what the suite doesn't cover

**Produces:**

```java
public CassandraJournalSpi(CqlSession session, String prefix, String tableName);
public void createSchema();
```

**Rules for the code:**

- **Change:** a batch of `UPDATE … WHERE key = ? AND n = 0 IF mark = ?` and the entry's `INSERT`. Applied: done. Refused: read the state again. Only a state that was just read may say that the journal has ended or is completed.
- **Unknown outcome** (timeouts, lost connections, too few nodes): wait 50 ms, and try the *same* change again, with the same mark, ID and expected mark. It is stored if the state has the own mark, or the row with the ID does. It can no longer happen once the state has another mark and the row isn't the own one. After 10 seconds the exception goes to the caller.
- **Turns:** one fair lock for each journal in a process. After a lost try, a random pause of up to 5 ms, which doubles up to 80 ms.
- **Remembered states:** a process remembers the last state of up to 10,000 journals, which saves the read before an append. An old one is harmless, because its mark no longer fits.
- **IDs:** the later of `last + 1` and the current time in milliseconds times 1,000,000. `start` is chosen the same way, so a new journal goes on above the one before it.
- **Create:** the change with `IF mark = null`. Refused: read the state. Live means `JournalAlreadyExistsException`; ended means the change with the ended state's mark.
- **Delete:** one batch that sets `gone` and deletes the range from `start` to `last`.
- **Read after:** the state first. It decides whether the journal lives, and if `last` isn't after the position, that was all. Otherwise the rows up to `last`, from the latest of the position, `start`, and a minute before the time that `longest` reaches back. It stops at 1,000 entries or 1 MB. If nothing came, the state is read again.
- **Read last:** the same, descending.
- Entries whose `expires` has passed are left out, whatever Cassandra still returns.
- **Consistency:** set on every statement, whatever the driver's default is. `QUORUM` with `SERIAL`; `LOCAL_QUORUM` with `LOCAL_SERIAL` if the driver's serial consistency is set to that.
- **Entries without a TTL:** before the first one is appended, the journal is put on the clean-up list; the append sets `listed`. The same goes for every row that would have a TTL which Cassandra refuses.

- [ ] **Step 1:** `CassandraJournalSpiContractIT extends JournalSpiContract`. Run it. Expected: most tests fail.
- [ ] **Step 2:** `CassandraJournalStorageIT`, with a wrapped session where a statement has to fail or wait:

| Test | Asserts |
|---|---|
| `an_append_whose_answer_is_lost_is_stored_once` | one entry, and the returned ID is its ID |
| `an_append_that_arrives_after_its_timeout_is_stored_once` | the first try reaches Cassandra only after the second |
| `a_lost_answer_is_recognised_after_others_have_appended` | another process appends in between: one entry |
| `a_create_whose_answer_is_lost_succeeds` | no `JournalAlreadyExistsException` |
| `processes_that_append_at_once_lose_nothing` | 4 SPIs, 2 threads each: all there, none twice, a reader sees them in order |
| `a_slow_append_does_not_take_a_live_journal_for_dead` | others append while its remembered deadline passes |
| `a_forgotten_journal_takes_no_more_entries` | state row gone: append throws, no row is left |
| `two_creators_of_a_dead_journals_name` | 20 rounds: exactly one wins, and its journal works |
| `a_long_journal_can_be_read_from_the_start` | 120,000 expired entries, then live ones: all live ones come |
| `a_name_used_again_shows_nothing_of_the_old_journal` | the old entries have TTLs and are still stored |
| `ttls_that_cassandra_refuses_work` | 30 years for an entry and for the retention |
| `a_page_ends_after_a_megabyte` | 3 entries of 800 kB: more than one call, all there |
| `all_statements_use_a_quorum` | with a session whose default is `LOCAL_ONE` |
| `an_idle_read_costs_one_query` | counted by the wrapped session |
| `a_stopped_server_is_an_error` | each operation throws |

- [ ] **Step 3:** Implement. Both classes pass. Then break the code on purpose in a copy, once for each rule above, and see that a test fails.
- [ ] **Step 4:** Repeat the contract's rules 5 and 7 for a minute. Then run the SPI itself on three nodes with a node killed, for the same checks as above. **Stop and tell James** if anything confirmed is missing, or if an append waits longer than 5 seconds while all nodes are up.
- [ ] **Step 5:** Commit: `feat!: Cassandra keeps the journal contract`.

### Task 2: Cleaning up

**Files:** Create `JournalSweep.java`; modify `CassandraJournalSpi.java`; test in `CassandraJournalSweepIT`.

- `sweep(max)` reads the next `max` journals of the clean-up list, from where this process stopped last, and returns how many it removed. For each:
  - **Alive, with the same `start`:** left alone.
  - **Ended, with the same `start`:** one batch sets `gone` and deletes its range.
  - **No state, or another `start`:** deletes the range from its `start` up to the new journal's, or up to a minute ago.
  - Then it leaves the list.
- One that fails is logged, stays on the list, and doesn't stop the others.

- [ ] **Step 1:** Tests: `entries_without_a_ttl_go_once_the_journal_has_ended`, `a_live_journal_is_left_alone`, `a_completed_journal_goes_after_its_retention`, `a_deleted_journal_leaves_the_list`, `a_new_journal_with_the_name_keeps_its_entries`, `a_journal_that_cannot_be_removed_does_not_hold_up_the_others`, `a_crash_between_list_and_append_does_no_harm`, `no_more_are_looked_at_than_asked_for`, `two_processes_can_sweep_at_once`, `journals_with_ttls_are_never_listed`. See them fail.
- [ ] **Step 2:** Implement. They pass, and so does the whole suite. Commit: `feat: clean up ended journals on Cassandra`.

### Task 3: Configuration, docs and the subscriber suite

**Files:** `CassandraProperties`, `CassandraJournalAutoConfiguration`, `substrate-cassandra-defaults.properties` and their tests; `CassandraJournalSubscriberContractIT`; `docs/backends/cassandra.md`, `docs/backends/index.md`, `docs/primitives/journal.md`, `docs/concepts/index.md`, `docs/reference/exceptions.md`, `docs/guides/getting-started.md`, `docs/guides/operating.md`, `llms.txt`, `context7.json`, `README.md`, the Javadoc of `JournalSpi` and `Sweepable`; `CHANGELOG.md`; the spec.

- [ ] **Step 1:** Settings under `substrate.cassandra.journal`, with a test for each:

| Setting | Change |
|---|---|
| `default-ttl` | gone; startup fails if it is set, and says why |
| `table-name` | the default becomes `substrate_journals`; the clean-up list's name is this plus `_cleanup` |
| `auto-create-schema` | creates both tables |

  Startup fails with an explanation if a table is missing or has other columns.
- [ ] **Step 2:** `CassandraJournalSubscriberContractIT`.
- [ ] **Step 3:** Docs: how journals are stored; the statements that create both tables by hand; what an append costs, the turns on one journal, and `paxos_variant: v2`; a journal is one partition, so keep it below some 100 MB; keep entry TTLs of one journal similar, and why; several data centers; the sweeper is needed only for entries without a TTL; clocks.
- [ ] **Step 4:** Every backend now keeps the contract, so remove "every backend but Cassandra" everywhere, and replace the table "How backends differ" with what is left of it: speed, limits and clean-up. This is the spec's last step, and there is nothing else in it.
- [ ] **Step 5:** Changelog, breaking: journals of earlier versions can't be read, and old and new nodes must not run side by side; the old table can be dropped; the settings; appends to one journal take turns. In the spec, correct Cassandra's row and the note on cleaning up.
- [ ] **Step 6:** Full build, Javadoc release build, strict docs build. Commit: `docs: journals on Cassandra`.
- [ ] **Step 7:** Review by someone who hasn't seen the code, on the most capable model (Fable), with the Review Focus above. Fix what it finds, each with a test that failed first. Open the pull request. Merging needs James's OK.

## For James to decide

- **The speed of one journal.** It drops from thousands of appends a second to some hundreds. No design that keeps rules 2, 5 and 7 on Cassandra avoids the lightweight transaction. Combining the appends that wait in one process into one batch would raise it for busy journals. The plan leaves that out until somebody needs it.
