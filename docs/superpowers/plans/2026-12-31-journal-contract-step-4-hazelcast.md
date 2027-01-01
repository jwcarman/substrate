# Journal Contract, Step 4: Hazelcast

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Journals on Hazelcast keep all eleven rules of the journal contract.

**Architecture:** A journal is one entry of an `IMap`: its record and its entries together. Every operation is an entry processor, which Hazelcast runs on the member that owns the key, one at a time for each key, and repeats on the backup. So every change is atomic without a lock. Hazelcast removes the map entry some time after the journal's deadline; whether a journal still lives, Substrate decides itself.

**Tech Stack:** Java 25, Hazelcast 5.7.0 (embedded in the tests, no Docker), JUnit 5.

**Spec:** `docs/superpowers/specs/2026-12-31-journal-contract-design.md`. It planned a lock on the key. This plan replaces that; see below.

## Global Constraints

- No warning suppressions, no star imports, no fully qualified names in code (today's `HazelcastJournalSpi` has some). New tests use snake_case, `@DisplayNameGeneration(ReplaceUnderscores.class)` and `@Nested`.
- `./mvnw -B -o -Pci verify -T 3` passes at the end of every task. Never `mvn install`.
- No rule of the suite can be skipped or switched off.
- Journals of earlier versions are not read, and never mistaken for new ones.
- Atom, Mailbox and Notifier on Hazelcast stay as they are.

## Review Focus

1. The member that owns a journal dies during an append, and Hazelcast sends the append again: it is stored once (Task 1).
2. A name is deleted and used again within the same millisecond: IDs still increase, and the old reference doesn't reach the new journal (Task 1).
3. TTLs under a second, and ones that aren't whole seconds: nothing ends early (Task 1).
4. Entries of 1 MB, 1,000 of them: a read returns a page that a member can send without stalling its other work (Task 1).
5. The application has configured the map itself, with eviction or another format (Task 3).

## What was tried

With a throwaway program on Hazelcast 5.7.0, members in one JVM:

- Eight threads appended to one journal in a cluster of three, and the owner was killed (three runs) or shut down (three runs). 576,532 appends confirmed, all stored, none twice, each under the ID that was returned, no errors.
- **Hazelcast counts TTLs in whole seconds and is early by up to one.** A map entry with a TTL of 300 ms was gone at once, one with 1 s after 0.13 to 0.83 s, one with 2 s after 1.8 s.
- A member and a client can both add the map's configuration at startup. Adding the same one again is fine. A different one is refused with `InvalidConfigurationException`, also when the application's own comes from its configuration file. A client can't read configurations.

Time for one operation with 200 bytes, by one thread:

| | One member | Two members, key on the other one |
|---|---|---|
| Append today (`Ringbuffer.add`, no checks) | 0.009 ms | 0.035 ms |
| Append by an entry processor, 99,000 entries in the journal | 0.007 ms | 0.039 ms |
| The same with a lock: lock, get, put, put, unlock | 0.038 ms | 0.162 ms |
| Append by an entry processor, map in `BINARY` format | 0.9–1.2 ms | not measured |
| Read the newest entry | 0.009 ms | 0.032 ms |
| Read 1,000 entries | 0.1 ms | 0.12 ms |

So the map needs the `OBJECT` format. `BINARY`, Hazelcast's default, serializes the whole journal for each append.

**The price:** the members need `substrate-hazelcast` on their class path. That is always so when they are embedded in the application. A separate cluster that applications reach as clients needs the jar added, as it already does for Atom. Today's Journal doesn't need it. The lock would avoid this, but takes four times as long, and a node that dies between its steps leaves half an append behind.

---

### Task 1: `HazelcastJournalSpi` keeps the contract

**Files:**
- Create in `substrate-hazelcast/src/main/java/org/jwcarman/substrate/hazelcast/journal/`: `StoredJournal.java`, `StoredEntry.java`, `CreateProcessor.java`, `AppendProcessor.java`, `CompleteProcessor.java`, `DeleteProcessor.java`, `ReadProcessor.java`
- Rewrite: `HazelcastJournalSpi.java`
- Test: create `HazelcastJournalSpiContractIT`, `HazelcastJournalStorageIT`, `StoredJournalTest`; delete `HazelcastJournalSpiTest` (it mocks calls that go away); keep of `HazelcastJournalSpiIT` what the suite doesn't cover
- Modify: `substrate-hazelcast/pom.xml` (`substrate-contract-tests`, test scope; both Jackson dependencies go)

**Produces:**

```java
public HazelcastJournalSpi(HazelcastInstance hazelcast, String prefix, String mapName, int maxEntries);

/** A journal as it is stored. Never changes: a write makes a new one, which shares the entries. */
final class StoredJournal implements Serializable {
  static StoredJournal created(long request, Duration inactivity, long now, Optional<StoredJournal> before);
  StoredJournal withEntry(long request, byte[] data, Duration ttl, long now, int maxEntries);
  StoredJournal completed(Duration retention, long now);
  StoredJournal deleted(long now);
  boolean isLive(long now);
  OptionalLong idOf(long request);                     // among the newest 256 entries
  List<StoredEntry> after(long id, long now, int atMost, long atMostBytes);
  List<StoredEntry> last(int count, long now);
  Duration keepFor(long now);                          // the TTL for Hazelcast
}

record StoredEntry(long id, long request, long time, long expires, byte[] data) implements Serializable {}
```

**What it holds:** `start`, `last` (the last ID given out), the inactivity TTL, the deadline, whether it is completed or deleted, the request that created it, and the entries in chunks of 256. An append copies the newest chunk and the list of chunks, never the entries.

**IDs:** `start` is the larger of the current time in ms times 1,000,000, and `last + 1` of the journal before it, if the map still has that. An entry's ID is `last + 1`. The token of a `JournalRef` is `start`.

**Deleting** leaves the record without its entries in the map for a minute, so that `create` sees `last`. It counts as gone for everything else.

**The TTL for Hazelcast** is the time to the deadline, rounded up to whole seconds, plus 2 s. None without a deadline, or beyond what an `int` of seconds holds. Nothing is left for `sweep`, which returns 0.

**The processors:**

- The time is the owner's clock, read once in `process`. The backup processor carries that time and uses it, so that the backup stores the same.
- Each call makes up a random `request`. A processor that finds its own request already done returns the same answer and changes nothing. That covers Hazelcast sending it again.
- They return a small result (`GONE`, `COMPLETED`, `TAKEN`, or the value), and `HazelcastJournalSpi` turns that into the exception.
- `ReadProcessor` is `ReadOnly`: no lock, no backup. A page is up to 1,000 entries or 1 MB, and at least one entry. `readLast` asks for pages backwards until it has enough.
- An append drops chunks in which every entry has expired, and the oldest chunks as long as `maxEntries` remain. So up to 255 entries more than `maxEntries` can be there.

- [ ] **Step 1: Failing tests.** `HazelcastJournalSpiContractIT` extends `JournalSpiContract`. `StoredJournalTest` covers each method above without Hazelcast, with cases just before and at each deadline. `HazelcastJournalStorageIT`:

| Test | Asserts |
|---|---|
| `an_append_sent_twice_is_stored_once` | the same `AppendProcessor` executed twice: one entry, the same ID both times |
| `a_create_sent_twice_succeeds` | the same `CreateProcessor` executed twice: the same `start`, no `TAKEN` |
| `a_name_used_again_at_once_continues_higher` | 200 times create, append, delete without a pause: every ID greater than all before |
| `short_ttls_do_not_end_early` | inactivity 300 ms and 1,500 ms: live until 50 ms before, gone at most 100 ms after |
| `a_page_holds_at_most_a_megabyte` | 20 entries of 300 kB: `readAfter` returns 3, repeated reads all 20 |
| `an_entry_larger_than_a_page_is_read` | one entry of 3 MB: returned |
| `the_oldest_entries_go_when_the_journal_is_full` | `maxEntries` 1,000, 3,000 appends: between 1,000 and 1,255 remain, the newest ones |
| `expired_entries_are_dropped` | 1,000 entries with a TTL of 1 ms, then one that lives: the stored journal holds at most 256 |
| `hazelcast_removes_an_expired_journal` | inactivity 1 s: the map is empty within 10 s |

- [ ] **Step 2:** Run them against today's code. Expected: most of the suite fails. Note which in the ledger.
- [ ] **Step 3:** Implement. Repeat the suite's rules 5 and 7 for a minute without a failure.
- [ ] **Step 4:** Measure 10,000 appends through the SPI, before and now, one thread and eight. **Stop and tell James** if one thread takes more than one and a half times as long. Commit: `feat!: Hazelcast keeps the journal contract`.

### Task 2: With several members, clients, and without Hazelcast

**Files:** Create `HazelcastJournalSubscriberContractIT` (extends `JournalSubscriberContract`, with the real `HazelcastNotifierSpi`), `HazelcastJournalNodesIT`.

All members join by TCP on 127.0.0.1, under a cluster name of their own.

- [ ] **Step 1: Tests:** the subscriber suite, and in `HazelcastJournalNodesIT`:

| Test | Asserts |
|---|---|
| `appends_from_two_members_are_read_in_order` | four threads each, and a reader on a third member |
| `nothing_is_lost_when_a_member_dies` | eight threads append, the owner is terminated: every confirmed entry is there once, under its ID |
| `a_backup_has_the_same_journal` | the owner is terminated: the entries, the completion and the deadline are as before |
| `a_client_can_use_journals` | all operations through a Hazelcast client |
| `a_stopped_instance_is_an_error` | each operation throws, none returns an empty result |

- [ ] **Step 2:** Commit: `test: Hazelcast journals with several members and without Hazelcast`.

### Task 3: Configuration and docs

**Files:** Modify `HazelcastProperties`, `HazelcastJournalAutoConfiguration`, `substrate-hazelcast-defaults.properties` and their tests; `docs/backends/hazelcast.md`, `docs/backends/index.md`, `docs/primitives/journal.md`, `docs/concepts/index.md`, `docs/reference/exceptions.md`, `docs/guides/native.md`, `docs/native-image-hints.md`, `llms.txt`, `JournalSpi`'s Javadoc; `CHANGELOG.md`.

- [ ] **Step 1:** Settings under `substrate.hazelcast.journal`, with a test for each:

| Setting | Change |
|---|---|
| `ringbuffer-ttl` | gone; startup fails if it is set, and says why |
| `ringbuffer-capacity` | gone, in the same way; the message names `max-entries` |
| `max-entries` | new, for each journal, 100,000; less than 1 is refused |
| `map-name` | new, `substrate-journals` |

- [ ] **Step 2:** The map's configuration, with a test for each line:

| Found | Then |
|---|---|
| none | add one: `OBJECT`, no eviction, one backup |
| the same, from another node | go on |
| the application's own, on a member | use it. Startup fails if its format isn't `OBJECT`, or if it evicts, or has a time to live or an idle time |
| the application's own, seen from a client | go on, with a warning that says what it must look like |

- [ ] **Step 3:** The Hazelcast page: how journals are stored; that members need the jar; how to configure the map, for more backups for example; that a journal lives on one member and must fit in its memory; that entries whose TTL has run out leave memory with later appends or with the journal; that after a network split Hazelcast keeps one side's version of a journal, and how its split-brain protection prevents that; that the members' clocks must agree. The other pages: Hazelcast moves to the backends that keep everything.
- [ ] **Step 4:** Changelog, breaking: journals of earlier versions can't be read, and old and new nodes must not run side by side; what is left in a cluster that keeps running (the ring buffers `substrate:journal:*` and the map `substrate-journal-completed`); the settings, the constructor, the jar on the members. An `ObjectMapper` is no longer needed.
- [ ] **Step 5:** In the spec, correct Hazelcast's row: an entry processor in place of the lock, and tried.
- [ ] **Step 6:** Full build, Javadoc release build, strict docs build. Commit: `docs: journals on Hazelcast`.
- [ ] **Step 7:** Review by someone who hasn't seen the code, on the most capable model, with the Review Focus above. Fix what it finds, each with a test that failed first. Open the pull request. Merging needs James's OK.
