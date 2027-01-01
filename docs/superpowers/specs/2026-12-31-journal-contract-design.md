# One Journal contract on every backend

Status: approved by James on 2026-12-31, to be part of 0.13.0. Built so far: RabbitMQ no longer offers
`Journal`, and `subscribeAfter` refuses a malformed ID at once.

## Why

Substrate's appeal is that an application can change its backend without changing its code. For
`Journal` that isn't true today. Only PostgreSQL and the in-memory backend keep the whole contract;
the other seven leave out parts of it, and none of them says so at runtime. On Redis, one short entry
TTL deletes a journal's older entries. On seven backends, `create` accepts a name already in use, and
a subscriber whose producer died waits forever. Odyssey documents these guarantees to its own users
and can't keep them.

## Goals

- Every backend that offers `Journal` keeps the same contract, below.
- One shared test suite states that contract, and every backend runs it.
- The "How backends differ" table for Journal goes away.

## Non-goals

- Atom and Mailbox. They have differences of their own, such as TTLs on NATS, and need their own design.
- Reading journals written by an earlier version (see Upgrading).
- Keeping entries past a configured length limit. Trimming the oldest entries stays allowed and
  documented.

## What would make this a failure

- A backend that quietly keeps less than the contract. If it can't keep a rule, it doesn't offer
  `Journal`, or refuses to start.
- A test suite that passes by skipping rules for some backends.

## The contract

A journal has a **record** from `create` until it is deleted or its lifetime ends. The record holds
the inactivity TTL, the deadline, whether the journal is completed, the last entry's position, and a
token that `create` makes up, which tells this journal from an earlier or later one with the same name.

1. **Create.** `create` atomically claims the name. It throws `JournalAlreadyExistsException` while a
   journal with that name is live, including a completed one still within its retention. A name whose
   journal expired or was deleted can be used again at once, and the new journal never shows the old
   one's entries or completion.
2. **Inactivity.** Without an `append` for the inactivity TTL, the journal expires. Each successful
   `append` starts the time again.
3. **Entry TTL.** It belongs to the one entry. A read never returns an entry whose TTL has run out,
   and no entry's TTL changes how long another lives. `Duration.ZERO` means the entry lives as long as
   its journal.
4. **Complete.** `complete` closes the journal and replaces its deadline with the retention TTL
   (`Duration.ZERO`: no deadline). When that runs out, nothing of the journal can be read any more.
   Completing again only changes the retention, which then runs from the latest call. Completing an expired journal throws
   `JournalExpiredException`.
5. **Append and complete are ordered.** Either an `append` comes first, and every subscriber still
   reading receives it before `Completed`, or `complete` comes first and the `append` throws
   `JournalCompletedException`. No append returns an ID and is then missed.
6. **Expired or gone.** An operation on a journal with no live record throws
   `JournalExpiredException`, however long ago it ended, and its subscribers end with `Expired`, or with
   `Deleted` if the deletion notice reached them. The first operation on a `connect` handle still throws
   `JournalNotFoundException`. `delete` can be repeated safely. Handles and subscriptions belong to one
   journal, not to its name: when the name is used again, the old ones get `JournalExpiredException` and
   `Expired`, and never read or write the new journal.
7. **Order.** Entries become visible in ID order, also with several nodes appending at once. A
   subscriber never moves past an entry that appears later with a lower ID, and never receives an entry
   twice.
8. **IDs.** IDs keep increasing for a name, also after its journal is deleted and created again.
   `subscribeAfter` with an ID that isn't in the backend's format throws `IllegalArgumentException` on
   the calling thread. A well-formed ID is a position, whether or not an entry with that ID still
   exists: entries after it are delivered.
9. **Failures.** A failed read or write throws. No backend turns an error into an empty result. A
   subscription tries a failed read again, and ends with `Errored` once reads have failed for
   `substrate.subscription.error-after`.
10. **Storage limits.** Substrate sets no store-wide age limit, since every journal now has its own
    deadline. `substrate.nats.journal.max-age` and `substrate.hazelcast.journal.ringbuffer-ttl` go
    away; startup fails with an explanation if one is still set. Length limits apply to each journal,
    never across journals.

11. **Transactions.** What `create`, `append`, `complete` and `delete` did has happened when they return,
   also when the caller is in a transaction of its own that rolls back later.

PostgreSQL and the in-memory backend don't keep all of this yet either:

- Both: once swept, a journal reads as empty (rule 6), and nothing tells two journals with one name
  apart. Malformed IDs fail late (rule 8).
- PostgreSQL updates the record and inserts the entry in two separate steps (rules 5 and 7).
- PostgreSQL's `create`, `delete` and `sweep` also change the record and the entries in separate steps. A
  journal created between the two steps of a sweep loses its first entries.
- In memory, an append takes its ID before it takes its turn (rule 7), two callers can both replace a
  dead journal (rule 1), and completing again counts the retention from the first call (rule 4).

## Approaches

| | What it does | Trade-off |
|---|---|---|
| **A. Strict, without RabbitMQ's Journal** (James's choice) | Every backend keeps a record per journal and the full contract. RabbitMQ stops offering Journal. | A real swap between backends. Slower appends; breaking for RabbitMQ Journal users. |
| B. Strict or refuse | Each backend declares what it keeps; `create` fails if the application needs more. | Nothing dropped, but changing backends can still break an application. |
| C. Keep the differences | Correct the Javadoc and test each backend against the documented table. | Cheapest. Applications still have to know their backend. |

For how a backend keeps the contract there were two ways. **Chosen:** each backend does it with its
own atomic operation. **Rejected:** core does it on top of a small key-value interface. That would
need less code, but checking the record and adding the entry would be separate steps on every
backend, which breaks rule 5.

## How each backend does it

Every append checks the record, renews the deadline and adds the entry in one atomic step.

| Backend | Record | Atomic append | Checked |
|---|---|---|---|
| In-memory | the map entry it has today | the map's `compute`, with the ID taken inside it | needs the fixes above |
| PostgreSQL | `substrate_journal`, as today | one transaction: the update locks the row, then the insert takes its ID | needs a test with concurrent appends |
| Redis | a hash beside the stream | one Lua script. Entries carry their own expiry; the key's expiry is the journal's. Record and stream share a hash tag so Redis Cluster keeps them together | not tried |
| MongoDB | one document per journal, which also holds its newest entries | one update of that document. Older entries move to a collection of their own, so there is no transaction and no replica set is needed | tried on 7: nothing lost or skipped in ten failovers of three members. Three quarters of today's speed with three members, and up to half in others |
| DynamoDB | the last item of the journal. Each item carries the state as of then | one conditional put that claims the next number, retried when another node won. `TransactWriteItems`, planned first, takes four times the write units | tried on LocalStack 3.8: no number given out twice, and one write unit an append as before |
| Cassandra | a row in the journal's partition. Static columns, planned first, can't be read once many entries have expired | one conditional batch in that partition | tried on 4.1 with three nodes: nothing lost in ten runs with competing writers, one with a node killed. Some hundreds of appends a second for each journal instead of thousands |
| Hazelcast | an entry in a map, which also holds the journal's entries | an entry processor, which runs alone on the key's owner. The lock planned first takes four times as long | tried on 5.7.0: nothing lost in six runs with a member lost |
| NATS | the last message on the journal's subject | publish only if the last message is still the one just read, retried otherwise | tried on 2.15.3: same refusals; 8 concurrent writers lost nothing |

Notes for the builder:

- **NATS cost, measured** against a local server: 0.34 ms an append instead of 0.17 ms. Eight writers
  on one journal needed about 3 retries for each append.
- **Reads** check the deadline and each entry's own expiry themselves. They never rely on the store
  having removed something: DynamoDB can take days, MongoDB about a minute.
- **Cleaning up** happens in the background, and the contract promises no time for it. The store's own
  expiry covers entries with a TTL. It can't cover entries without one on DynamoDB and Cassandra, whose
  lifetime follows the journal's moving deadline. So DynamoDB needs an index of deadlines, Cassandra a list of
  the journals with such entries, and both a real `sweep`.
- **NATS limits.** `max-messages` covers the whole stream today, so busy journals could push out a quiet
  one's last message, which is its record. It becomes a limit for each subject, which always keeps the
  newest message.
- **Clocks.** Use the store's clock where the atomic step can read it. Elsewhere use the node's, and
  document that nodes' clocks must agree to within a second or so.
- **IDs** come from a position kept in the record on MongoDB, DynamoDB, Cassandra, Hazelcast and Redis.
  A new journal's position starts from the current time, with room below each millisecond for many
  entries, so a name used again always continues higher (rule 8) unless a clock is set back. NATS and
  PostgreSQL keep the store's own IDs, which only grow.

## Changes in core

- `JournalSpi.idOrder()` is no longer optional: every backend's IDs have an order, and it refuses
  malformed ones.
- `create` returns a `JournalRef`, the key and the token. A `connect` handle looks it up on first use, and
  every other `JournalSpi` call takes it. This comes first, because every backend depends on it.
- **Notices and shared readers go by key and token**, not by key. A notice that a journal was deleted, if it
  comes late, must not end the subscribers of a new journal with the same name.
- `AbstractJournalSpi.create` loses its empty default, so a backend can't forget it.
- `JournalSpi`'s Javadoc states the contract, and `Journal`'s drops "backends that manage retention at
  the stream level ignore the value".

## The shared test suite

An abstract JUnit class, `JournalSpiContract`, with one nested class for each rule, in a module of its
own that is never published: a published test jar would add to every release on Maven Central. Each
backend's integration test extends it and supplies its SPI. It covers what the bugs of December 2026
showed was missing: empty journals, more than 1,000 entries, more than 1 MB, reading everything, and
using a deleted name again.

- Rules 5 and 7 are tested with concurrent appenders and a `complete` in the middle, on real servers.
- Expiry tests use TTLs of one or two seconds and wait on a condition, not a fixed sleep.
- Each backend's run should take about a minute at most.
- A second, small suite runs through the public API with a real notifier: `Expired`, `Deleted`,
  `Completed` and a malformed ID.

## RabbitMQ

`substrate-rabbitmq` keeps its notifier and loses its Journal: `RabbitMqJournalSpi`, its
auto-configuration, its `substrate.rabbitmq.journal.*` properties and the stream client dependency. A
RabbitMQ stream has no conditional publish and nowhere to keep a record, so rules 1 and 5 can't be
kept. The changelog says to add another backend for `Journal`; RabbitMQ can go on as the notifier.

Startup fails if a `substrate.rabbitmq.journal.*` property is still set, with a message that says what to
do. An application that never set one and has no other backend gets the in-memory journal with a logged
warning, the same as with any backend that has no Journal. Failing there too would break applications
that use RabbitMQ only for notifications.

## Upgrading

Except on PostgreSQL, journals written by an earlier version have no record and can't be read.
Applications should finish or drain their journals before upgrading, and old and new nodes must not run
side by side. PostgreSQL gets the new column through its changelog.

Old data is never mistaken for new, also when an application names its own storage. On Redis, MongoDB,
Hazelcast and NATS, the new keys and subjects carry a layout marker. NATS needs that in any case, since
two streams can't share subjects. On Cassandra and DynamoDB the default table name changes, and startup
fails with an explanation if a table that the application named has the old layout. The changelog lists
what can be removed afterwards.

## Order of work

Each step is its own pull request.

1. The contract in Javadoc, the shared suite, core's changes, and the in-memory backend and PostgreSQL
   passing it. The other backends take the new method signatures and otherwise stay as they are.
2. One backend at a time: Redis, NATS, Hazelcast, MongoDB, DynamoDB, Cassandra.
3. Replace the docs table with the contract.

Until step 3, backends that don't pass yet don't run the suite, and the docs table stays. Snapshots
between the steps can change how a backend stores journals, so nobody should keep data across them.

## Decisions

1. **Release.** The contract is part of 0.13.0, which isn't released before all backends keep it. Until
   then there are snapshots. James prefers few releases, to go easy on Maven Central's storage.
2. **MongoDB** needs no replica set, as first thought here: an append and a completion change the same
   document, so they can't pass each other.
3. **PostgreSQL** writes to a journal in transactions of its own (rule 11), so an ID that was returned is
   always readable, and a slow caller can't block a journal's other appenders. An append no longer rolls
   back with the caller, and needs a second database connection for a moment when the caller holds one.
   This has to cover `create` too: an append on a connection of its own couldn't see a journal that the
   caller's open transaction had created.

## Left to the builder

Names and layouts of keys, tables and fields; retry limits and back-off; the exact startup messages;
batch sizes.
