# Journal Contract, Step 2: Redis

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Journals on Redis keep all eleven rules of the journal contract.

**Architecture:** Each journal is two keys: a hash that is its record, and a stream with its entries. Every operation is one Lua script, which Redis runs without anything in between, so it checks the token and does its work in one step. Both keys carry the journal's deadline as their own expiry. Each entry carries its expiry as a field, and reads leave out what has expired.

**Tech Stack:** Java 25, Lettuce, Redis 7, JUnit 5, Testcontainers.

**Spec:** `docs/superpowers/specs/2026-12-31-journal-contract-design.md`

## Global Constraints

- No warning suppressions, no star imports, no fully qualified names in code. New tests use snake_case, `@DisplayNameGeneration(ReplaceUnderscores.class)` and `@Nested`.
- `./mvnw -B -o -Pci verify -T 3` passes at the end of every task. Never `mvn install`.
- No rule of the suite can be skipped or switched off.
- Time comes from Redis (`TIME`), never from the node.
- Journals of earlier versions are not read, and never mistaken for new ones.
- Atom, Mailbox and Notifier on Redis stay as they are.

## Review Focus

1. The first few hundred entries of a journal have expired and later ones have not: a subscriber gets the later ones, and doesn't take an empty page for the end (Task 1).
2. Redis, short of memory, evicts a journal's stream but not its record, or the other way round: the journal counts as expired, and never reads as empty (Task 1).
3. Redis restarts, or its script cache is flushed: the next operation works (Task 1).
4. The connection breaks after `create` reached Redis, and Lettuce sends it again: the caller gets its journal, not `JournalAlreadyExistsException` (Task 1).
5. A journal is deleted, created and appended to within one millisecond: its IDs still continue higher (Task 1).

## What was tried

On Redis 7.4.12, with the scripts below: a second `create` and a wrong token are refused; an entry with a short TTL expires by itself; a journal whose stream was removed counts as gone. One name deleted and created 20,000 times gave 60,000 IDs, up to 19 in one millisecond, none out of order.

Speed, with 200-byte entries on a local server, three rounds that agree within a tenth or so. Today an append is two commands, `XADD` and `EXPIRE`:

| | Today, both commands | The script |
|---|---|---|
| One client, time for an append | 0.046 ms | 0.039 ms |
| Eight clients, appends a second | about 112,000 | about 73,000 |

A single producer gets a little faster, since it waits for one answer instead of two. A busy server can take about a third fewer appends in total.

---

### Task 1: `RedisJournalSpi` keeps the contract

**Files:**
- Create: `substrate-redis/src/main/java/org/jwcarman/substrate/redis/journal/RedisScript.java`
- Create: `substrate-redis/src/main/resources/org/jwcarman/substrate/redis/journal/{create,find,append,read-after,read-last,complete,is-complete,delete}.lua`
- Rewrite: `RedisJournalSpi.java`
- Test: create `RedisJournalSpiContractIT`, `RedisJournalStorageIT`; delete `RedisJournalSpiTest` (it mocks the commands that go away); keep of `RedisJournalSpiIT` what the suite doesn't cover
- Modify: `substrate-redis/pom.xml` (`substrate-contract-tests`, test scope), `docs/guides/native.md` if it lists resources

**Produces:**

```java
public RedisJournalSpi(RedisCommands<String, String> commands, String prefix, long maxLen);

/** A script that Redis remembers: sent by its digest, and in full when Redis doesn't know it. */
final class RedisScript {
  static RedisScript load(String name);
  List<Object> run(RedisCommands<String, String> commands, String[] keys, String... arguments);
}
```

**Keys**, for the backend key `substrate:journal:orders`:

| Key | Type | Holds |
|---|---|---|
| `{substrate:journal:orders}:record` | hash | `token`; `inactivity` in ms, 0 for none; `completed` once it is; `ms` and `seq` of the last ID |
| `{substrate:journal:orders}:entries` | stream | for each entry `data` (Base64) and `expires` (ms since the epoch, or empty) |

The braces keep both on one node of a cluster, should Substrate support clusters one day. They also keep the new keys apart from those of earlier versions.

**Scripts.** Each begins with the same check: no record, another token, or a record with a last ID but no stream all mean *gone*, which becomes `JournalExpiredException`.

- `create`: an existing record with this very token counts as success (Review Focus 4). Any other existing record: `JournalAlreadyExistsException`. Otherwise it deletes a leftover stream and writes the record.
- `append`: refuses a completed journal. Then the ID: Redis' time in ms, with the microseconds within it times 1,000 as the sequence, or the last ID's sequence plus one if that isn't higher. It adds the entry with `MAXLEN ~`, stores the ID in the record, and sets both keys' `PEXPIREAT` to now plus the inactivity TTL.
- `append` also removes the stream's first two entries if they have expired. That keeps up with appends that share one TTL. Where TTLs are mixed, an expired entry can stay behind a living one until `max-len` pushes it out; reads leave it out all the same.
- `read-after`, `read-last`: return Redis' time and up to 100 entries. Java drops the expired ones and asks for the next page until it has an entry, or enough for `readLast`, or the stream ends. Every page checks the record again.
- `complete`: sets `completed`, and both keys' expiry to the retention, or none for zero.
- `delete`: `UNLINK`s both keys if the token matches, and returns whether it did.

An entry's timestamp is its ID's milliseconds. An inactivity, entry or retention TTL above zero but under a millisecond counts as one.

- [ ] **Step 1: Failing tests.** `RedisJournalSpiContractIT` extends `JournalSpiContract`. `RedisJournalStorageIT`:

| Test | Asserts |
|---|---|
| `reads_past_pages_of_expired_entries` | 250 entries with a TTL of 50 ms, then one that lives: `readAfter` from the start returns that one; so does `readLast(5)` |
| `a_journal_whose_stream_was_evicted_is_gone` | `DEL` the stream key: `readAfter`, `append` and `complete` throw `JournalExpiredException`; `create` works |
| `a_journal_whose_record_was_evicted_is_gone` | the same for the record; the new journal doesn't show the old entries |
| `works_after_the_script_cache_is_flushed` | `SCRIPT FLUSH` between two appends |
| `a_create_that_is_sent_twice_succeeds` | the script run twice with one token |
| `ids_grow_when_a_name_is_reused_at_once` | 2,000 times delete, create, append: every ID higher than the one before |
| `both_keys_expire_with_the_journal` | `PTTL` of both within the inactivity TTL after an append, within the retention after `complete`, -1 after `complete` with zero |
| `expired_entries_are_removed_by_later_appends` | 100 entries with a TTL of 50 ms, then 100 that live: `XLEN` is 100 |
| `does_not_touch_a_journal_of_an_earlier_version` | an old stream and `:completed` key under the same name: `find` is empty, `create` works, the old keys are still there |

- [ ] **Step 2:** Run them against today's code. Expected: most of the suite fails, on rules 1 to 6. Note which in the ledger.
- [ ] **Step 3:** Implement. Repeat the suite's rules 5 and 7 for a minute without a failure.
- [ ] **Step 4:** Measure 10,000 appends to one journal through the SPI, before and after: one thread, and eight. **Stop and tell James** if one thread takes more than twice as long.
- [ ] **Step 5:** Commit: `feat!: Redis keeps the journal contract`.

### Task 2: With several nodes, and without Redis

**Files:** Create `RedisJournalSubscriberContractIT` (extends `JournalSubscriberContract`, with the real `RedisNotifierSpi`), `RedisJournalFailureIT`.

- [ ] **Step 1: Tests:**

| Test | Asserts |
|---|---|
| the subscriber suite | `Expired`, `Deleted`, `Completed` and malformed IDs through the public API |
| `appends_from_two_nodes_are_read_in_order` | two SPIs with connections of their own, four threads each, and a reader that follows on a third |
| `an_unreachable_redis_throws` | rule 9: with the container paused and a command timeout of 500 ms, each operation throws `RedisException`, and none returns an empty result; after it goes on, the same SPI works |

- [ ] **Step 2:** `RedisJournalFailureIT` starts a container of its own, since it pauses it. Commit: `test: Redis journals with several nodes and without Redis`.

### Task 3: Configuration and docs

**Files:** Modify `RedisProperties`, `RedisJournalAutoConfiguration`, `substrate-redis-defaults.properties` and their tests; `docs/backends/redis.md`, `docs/primitives/journal.md`, `docs/guides/getting-started.md`, `docs/concepts/index.md`; `CHANGELOG.md`.

- [ ] **Step 1:** Remove `substrate.redis.journal.default-ttl`. It never had an effect through the Journal API. An application that still sets it starts as before.
- [ ] **Step 2:** The Redis page: how journals are stored; that both keys need a Redis that doesn't evict (`maxmemory-policy noeviction`), and what happens otherwise; that Redis replicates asynchronously, so a failover can lose the latest entries; that Lettuce sends a command again when the connection breaks, so that an entry can then be stored twice, with two IDs. Drop the paragraphs on 200 entries, stream-wide TTLs and the partial lifecycle.
- [ ] **Step 3:** The journal page: Redis moves to the row of backends that keep everything, here and in the texts around the table.
- [ ] **Step 4:** Changelog, breaking: journals of earlier versions can't be read, and which keys to delete by hand, since those without a TTL stay forever; old and new nodes must not run side by side; `create` throws for a taken name; the constructor and the property.
- [ ] **Step 5:** Full build, Javadoc release build, strict docs build. Commit: `docs: journals on Redis`.
- [ ] **Step 6:** Review by someone who hasn't seen the code, on the most capable model, with the Review Focus above. Fix what it finds, each with a test that failed first. Open the pull request. Merging needs James's OK.
