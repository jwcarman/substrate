# Journal Contract, Step 3: NATS

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Journals on NATS keep all eleven rules of the journal contract.

**Architecture:** All journals share one JetStream stream, each with a subject of its own. The last message on the subject is the journal's record: its headers and its time say whether the journal lives, is completed, and until when. Every write names the message it expects to be last, and NATS refuses it if another came first; then it looks again. NATS removes expired messages by itself, and a sweep removes what is left of dead journals.

**Tech Stack:** Java 25, jnats 2.25.2, NATS Server 2.11 or later, JUnit 5, Testcontainers.

**Spec:** `docs/superpowers/specs/2026-12-31-journal-contract-design.md`

## Global Constraints

- No warning suppressions, no star imports, no fully qualified names in code (today's `NatsJournalSpi` has some). New tests use snake_case, `@DisplayNameGeneration(ReplaceUnderscores.class)` and `@Nested`.
- `./mvnw -B -o -Pci verify -T 3` passes at the end of every task. Never `mvn install`.
- No rule of the suite can be skipped or switched off.
- Journals of earlier versions are not read, and never mistaken for new ones.
- Atom, Mailbox and Notifier on NATS stay as they are.

## Review Focus

1. The newest message disappears by its TTL and an older one becomes the last: a completed, deleted or expired journal must not come back to life (Task 1).
2. A journal has more than 1,000 entries, or thousands of expired ones before a living one: everything living is read (Task 1).
3. A publish times out although NATS stored it: the next append works and doesn't rely on an outdated position (Task 2).
4. The stream already exists, with replicas or a placement that an administrator set: starting an application leaves those as they are (Task 4).
5. Names that differ only by `:`, `.` or `-`, or contain spaces, `*` or `>`: they are different journals, and all work (Task 1).

The servers of a cluster have clocks of their own. A deadline can be off by as much as they differ when the leader changes. The NATS page says so (Task 4).

## What was tried

On NATS 2.10.29, 2.11.0 and 2.15.4, and on a cluster of three 2.15.4 servers with three replicas:

- A write that expects an outdated last message is refused with error 10071, and in the cluster also with 10164.
- In the cluster, six writers and three readers on three servers for 20 seconds: 27,764 appends confirmed, 27,764 stored, no reader ever saw an older last message than one already confirmed. This needs `allowDirect(false)`, so that the stream's leader answers.
- When the last message expires by its TTL, the one before it becomes the last, and is what NATS then compares with.
- NATS 2.10 accepts a message TTL and ignores it. The stream's configuration, as the server returns it, tells whether TTLs work.
- The last message of each of 10,000 journals, headers only: about 20 ms in all.
- A read leaves its consumer on the server for a while: 20 reads, 20 consumers. It has to be deleted.

**A bug on `main`:** a journal with more than about 1,000 entries can't be read from the start. The consumer expects acknowledgements, NATS stops after 1,000 without one, and the read throws. Consumers without acknowledgements read 9,000 entries in about 20 ms.

Time for one append with 200 bytes, on one local server, and in the cluster:

| | One server | Cluster |
|---|---|---|
| Today, no checks | 0.12–0.16 ms | not measured |
| Read the last message, then publish (Task 1) | 0.26–0.29 ms | 0.49 ms |
| Publish after the position remembered from the last append (Task 2) | 0.12–0.13 ms | 0.28 ms |

Eight threads of one node on one journal needed 4 to 6 retries for each append, 32 threads 14 to 20. When they take turns within the node there are none, and it is as fast or faster (Task 2).

Reading the last message takes 0.14 ms, and a consumer 1 to 2 ms.

---

### Task 1: `NatsJournalSpi` keeps the contract

**Files:**
- Create in `substrate-nats/src/main/java/org/jwcarman/substrate/nats/journal/`: `JournalMessage.java`, `JournalStream.java`, `ServerClock.java`
- Rewrite: `NatsJournalSpi.java`
- Test: create `NatsJournalSpiContractIT`, `NatsJournalStorageIT`, `JournalMessageTest`; delete `NatsJournalSpiTest` (it mocks calls that go away); keep of `NatsJournalSpiIT` what the suite doesn't cover
- Modify: `substrate-nats/pom.xml` (`substrate-contract-tests`, test scope); `NatsTestContainer` (a fixed version, `nats:2.15.4`)

**Produces:**

```java
public NatsJournalSpi(Connection connection, String prefix, String streamName,
    long maxMessages, Duration fetchTimeout, int tailBatchSize);

/** One message of a journal, with what its headers say. */
record JournalMessage(long sequence, Instant time, Kind kind, long start, Duration inactivity,
    Duration ttl, Optional<Duration> serverTtl, long previous, byte[] data) {
  enum Kind { CREATED, ENTRY, COMPLETED, DELETED }
  boolean isLive(Instant now);      // of the journal, when this is its last message
  boolean isReadable(Instant now);  // of an entry
}

/** The stream: requests, error codes, subjects. Knows nothing of the contract. */
final class JournalStream {
  Optional<JournalMessage> last(String key);
  Optional<JournalMessage> get(long sequence);
  OptionalLong publish(String key, JournalMessage message, long expectedLast); // empty: refused
  List<JournalMessage> read(String key, long from, long to, int atMost);
  void purge(String key, long upTo);              // inclusive
  Map<String, JournalMessage> lastOfEach();       // by subject, without data
}

/** NATS' time, from the node's clock and a difference that is measured again every minute. */
final class ServerClock { Instant now(); }
```

**The stream:** default name `substrate-journals`, subjects `substrate.journals.<stream name>.<key>`, file storage, `maxMessagesPerSubject(maxMessages)`, no age limit and no limit for the whole stream, `allowMessageTtl()`, `allowDirect(false)`. In `<key>`, every byte but ASCII letters, digits, `-` and `_` becomes `%` and two hex digits.

**The headers:** `kind`; `start`, the sequence of the journal's `CREATED` message, on all others; `inactivity`; `ttl`, the entry's or the retention. All in ms, 0 for none. NATS itself keeps the expected last sequence as a header, which gives `previous`, and the time of the message.

**Whether a journal lives** follows from its last message:

| Last message | Lives until |
|---|---|
| none, or `DELETED` | not at all |
| `CREATED`, `ENTRY` | its time plus `inactivity` |
| `COMPLETED` | its time plus `ttl` |

The token of a `JournalRef` is `start`. A dead journal, or a last message with another `start`, means `JournalExpiredException`.

**The TTL given to NATS** must keep a message until no earlier one could make the journal live again. In whole seconds, rounded up; none if any part of it is none:

| Message | TTL |
|---|---|
| `CREATED` | `inactivity` |
| `ENTRY` | the longer of its own and `inactivity` |
| `COMPLETED`, `DELETED` | the longest of its own, `inactivity`, and what is left of the TTL that NATS was given for the message before it, if that is `COMPLETED` |

More seconds than an `int` holds count as none. What stays without a TTL is left to `sweep`.

**Operations.** Writes read the last message, check, and publish expecting it. A refusal (10071 or 10164) means starting again.

- `create`: refuses if the journal lives. Afterwards it purges everything before its message; if that fails, nothing is wrong, since reads begin at `start`.
- `append`, `complete`: as the contract says. The ID is the sequence.
- `delete`: publishes `DELETED`, then purges up to and including it. Returns whether it published.
- `readAfter`: a position before `start` counts as `start`. It looks at the last message. Nothing newer than the position: empty. Otherwise it goes back from there by `previous`, up to 8 messages, which spares the usual reader a consumer. Beyond that, or if one is missing, a consumer reads up to 1,000 messages from the position. A page without a readable entry is followed by the next.
- `readLast`: the same way back, up to 100 messages; beyond that everything from `start` is read.
- Consumers: no acknowledgements, in memory, and deleted when the read ends, also when it fails. A page ends at the last sequence seen before; one that doesn't get there in time throws.
- `sweep(max)`: `lastOfEach`, and purges up to `max` dead journals up to the message that showed it. A journal created meanwhile has higher sequences and isn't touched.

- [ ] **Step 1: Failing tests.** `NatsJournalSpiContractIT` extends `JournalSpiContract`. `JournalMessageTest`: the two tables above, one case for each line, and a limit case just before and at the deadline. `NatsJournalStorageIT`:

| Test | Asserts |
|---|---|
| `a_completed_journal_stays_gone_when_nats_removes_its_messages` | inactivity 5 s, `complete` with 1 s, then with 5 s, then with 1 s: from the end of the last on, `find` is empty for 8 s |
| `a_deleted_journal_stays_gone_without_the_purge` | a `DELETED` message published without purging: `find` is empty for 3 s, with an inactivity of 2 s |
| `reads_more_than_a_thousand_entries` | 2,500 entries: all from `readLast`, all by repeated `readAfter` |
| `reads_past_thousands_of_expired_entries` | 2,500 entries with a TTL of 1 ms, then one that lives: `readAfter` from the start returns it |
| `reads_back_past_a_missing_message` | the message before the last removed by hand: `readAfter` and `readLast` return the rest |
| `similar_names_are_different_journals` | `a:b`, `a.b`, `a-b`, `a b`, `a*`, `a>`, `ä`: each has its own entry only |
| `reads_leave_no_consumers` | the stream has none after 20 reads of 20 entries each |
| `a_sweep_removes_dead_journals_only` | entries without a TTL, a dead and a live journal: 1 swept, the dead one's subject empty, the live one whole |
| `a_busy_journal_does_not_push_out_a_quiet_one` | `maxMessages` 10, 50 appends to one: the other still has its entry |
| `the_node_clock_does_not_matter` | `ServerClock` with a node clock an hour off, either way: within a second of NATS |

- [ ] **Step 2:** Run them against today's code. Expected: most of the suite fails. Note which in the ledger.
- [ ] **Step 3:** Implement. Repeat the suite's rules 5 and 7 for a minute without a failure.
- [ ] **Step 4:** Run the journal tests on NATS 2.11.0 too. Commit: `feat!: NATS keeps the journal contract`.

### Task 2: Appends without a read

**Files:** Create `JournalPositions.java`; modify `NatsJournalSpi`. Test: `NatsJournalPositionsIT`.

**Produces:** for each of the 10,000 journals used last, what the node's latest append to it left behind: its sequence, `start`, `inactivity`, and when the append was sent, by `System.nanoTime()`; and a lock, so that the node's threads take turns.

An append expects the remembered sequence without reading first, if less than half the inactivity TTL has passed since. That is safe, because any other write moves the last message on, and NATS then refuses. After a refusal, any error, or more time, it reads as in Task 1. An error forgets the position.

- [ ] **Step 1: Failing tests:**

| Test | Asserts |
|---|---|
| `a_second_append_sends_one_request` | 100 appends by one node: at most 110 messages out by `Connection.getStatistics()`; fails before, with about 200 |
| `another_nodes_append_is_noticed` | two SPIs in turn, 50 times: 100 entries, in order |
| `another_nodes_complete_is_noticed` | the first SPI's next append throws `JournalCompletedException` |
| `a_name_used_again_by_another_node_is_noticed` | the old ref's append throws `JournalExpiredException`, and the new journal is empty |
| `an_append_after_a_lost_answer_works` | a connection that loses one answer: that append throws, the next is stored |
| `an_expired_journal_is_not_revived` | inactivity 1 s, wait 1.5 s: the append throws |

- [ ] **Step 2:** Implement. Repeat the suite's rules 5 and 7 for a minute.
- [ ] **Step 3:** Measure 10,000 appends through the SPI, before the first task and now: one thread, and eight. **Stop and tell James** if one thread takes more than one and a half times as long. Commit: `perf: appends on NATS remember their position`.

### Task 3: With several nodes, and without NATS

**Files:** Create `NatsJournalSubscriberContractIT` (extends `JournalSubscriberContract`, with the real `NatsNotifierSpi`), `NatsJournalNodesIT`.

- [ ] **Step 1: Tests:** the subscriber suite; `appends_from_two_nodes_are_read_in_order` (two SPIs with connections of their own, four threads each, and a reader on a third); `a_closed_connection_is_an_error` (each operation throws, none returns an empty result).
- [ ] **Step 2:** By hand, not as a test in the build: the contract suite and a minute of appends against a cluster of three with three replicas. Restart the leader in the middle. No confirmed append may be missing. Commit: `test: NATS journals with several nodes and without NATS`.

### Task 4: Configuration and docs

**Files:** Modify `NatsProperties`, `NatsJournalAutoConfiguration`, `substrate-nats-defaults.properties` and their tests; `docs/backends/nats.md`, `docs/primitives/journal.md`, `docs/guides/getting-started.md`, `docs/concepts/index.md`, `docs/reference/exceptions.md`, `llms.txt`, `JournalSpi`'s Javadoc; `CHANGELOG.md`.

- [ ] **Step 1:** Settings, with a test for each:

| Setting | Change |
|---|---|
| `max-age` | gone; startup fails if it is set, and says why, as `RabbitMqAutoConfiguration` does |
| `max-messages` | now for each journal, still 100,000; includes its created and completed messages |
| `stream-name` | default `substrate-journals` |
| `fetch-timeout` | default 2 s instead of 50 ms; it only decides when a read has failed |

- [ ] **Step 2:** Startup, with a test for each: it fails with an explanation if the server ignores message TTLs (older than 2.11), and if a stream with that name has other subjects than ours, such as one of an earlier version. An existing stream of ours keeps every setting that Substrate doesn't need, among them replicas and placement.
- [ ] **Step 3:** The NATS page: how journals are stored; NATS 2.11 or later; how to give the stream replicas (`nats stream edit substrate-journals --replicas 3`), since it starts with one; that an append whose answer is lost may be stored, so that trying again stores it twice; that a stream deleted by hand starts its IDs again; that a cluster's servers need clocks that agree. The other pages: NATS moves to the backends that keep everything.
- [ ] **Step 4:** Changelog, breaking: journals of earlier versions can't be read, and old and new nodes must not run side by side; how to remove what is left (`nats stream rm substrate-journal`, `nats kv del substrate-journal-completed`); the settings, the constructor, the server version. Fixed: reading journals with more than 1,000 entries.
- [ ] **Step 5:** Full build, Javadoc release build, strict docs build. Commit: `docs: journals on NATS`.
- [ ] **Step 6:** Review by someone who hasn't seen the code, on the most capable model, with the Review Focus above. Fix what it finds, each with a test that failed first. Open the pull request. Merging needs James's OK.
