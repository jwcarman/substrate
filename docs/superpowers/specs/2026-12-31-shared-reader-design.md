# One shared reader per key instead of a poll per subscriber

Status: approach approved by James on 2026-12-31, with two changes: journals first, and a measurement of
keys with one subscriber before and after. Nothing here is built.

## Why

Every open subscription reads its backend at least once a second, also when nothing happens. James:
"A poll for each subscriber feels heavy." And when something does change, every subscriber reads it for
itself. Measured on the in-memory backend in December 2026: 1,000 idle subscribers of one journal make
about 2,000 reads a second, all asking the same thing.

Clew had the same problem with its event streams and solved it: each node has one reader for each event
name, and all streams of that event share what it reads. This design brings that to Substrate, adapted
where Substrate differs: it can have very many keys, its values expire, and a subscriber needs `Deleted`,
`Expired` and `Completed`.

## Goals

- Backend reads depend on the number of **keys** with subscribers on a node, not on the subscribers, both
  while idle and when something changes.
- No change waits longer than it does today, with or without a notifier.
- An application's code doesn't change. The notifier SPI stays as it is, and the storage SPIs get one
  optional method, for journals.

## Non-goals

- Fewer reads for many keys with one subscriber each. See [Later](#later).
- Pushing data through backends' own streams, watches or blocking reads.
- Cleaning up subscriptions that an application drops without closing. The sweepers.

## What would make this a failure

- A change or an end that a subscriber never learns about.
- A subscriber that gets a value older than the one it already had, or a journal entry twice.
- Memory that grows with the number of journals until the node runs out.
- Keys with one subscriber that cost noticeably more than they do today.

## Approaches

| | Backend reads | Trade-off |
|---|---|---|
| **A. One shared reader per key** (proposed; Clew's way) | one per key a second, and one per change | a subscriber has to join what is shared at the right place |
| B. One watcher per node that checks many keys in one call, while subscribers read for themselves | fewest while idle | a new method in every SPI, a second loop, its own failure handling. A change still makes every subscriber read. Clew built the check for all keys at once and dropped it for these reasons |
| C. Only make the interval configurable | fewer, still per subscriber | trivial, but every change without a notifier, and every expiry, comes later |
| D. Use each backend's push feature | none | a different implementation for each backend, and expiry still needs something else |

An earlier draft of this document proposed B, with a heartbeat through the notifier and a 10-second
interval while it works. That is left out too: it adds a lot, and only pays with very many keys.

## How it works

**The reader.** While a key has at least one subscriber on a node, the node has one reader for it, on one
virtual thread. It reads the backend, publishes what it found to the key's subscribers, and waits until a
notification comes or the primitive's `poll-interval` (1 second by default) has passed. Then it reads again, whichever it was. So a lost
notification, a lagging replica or an expiry is noticed at the next read, as today. The last subscriber to
leave ends the reader. Every way in which a subscription becomes inactive counts as leaving: an end, a
failed decoding, `cancel`, shutdown, and an interrupted `next`. The last one leaks its poll today.

**Notifications** go to the reader, not to each subscriber, and it acts on them at once. Those that come
during a read are answered together by one more, so a key never has more than one shared read at a time.
Clew also keeps reads 50 ms apart. Substrate doesn't: a stream of tokens would arrive in clumps.
`Deleted` is the exception: it ends the subscribers right on the notifier's thread, as today, and never
waits for a read.

The reader only wakes subscribers. It never waits for one, however full that one's queue is. If its thread
ends unexpectedly, it gives up its key and ends its subscribers with `Errored`.

**Joining.** A subscriber registers first, and then asks for a new read. It uses only reads that **started
after it registered**, which a counter raised before each backend call decides. Otherwise it could get a
value older than the snapshot it passed to `subscribe`.

**Ending.** When a reader finds that a key has ended, it gives up the key in the same step. Whoever
subscribes after that gets a new reader, also while old subscribers haven't collected the end yet. So a key
that is created again never shows a new subscriber the old expiry or completion. An end that was read applies
to the subscribers that registered before that read began. **The others go to the key's next reader at once**,
whichever end it was. A deletion notice gives up the key too, before it ends the subscribers, and ends all of
them. A late one can still end a new subscriber, as it can today: it names only the key. Tokens fix that for
journals (see "With the journal contract").

The reader also gives up its key as soon as its last subscriber leaves, even if a read is still running. Its
thread ends when that read returns.

### Atoms and mailboxes

The reader publishes the newest state: the raw value and its token, or the value of a mailbox. A
subscriber compares the token with the last one it saw and decodes the value itself, on the thread that
calls `next`. So one subscriber's failed decoding ends only that subscription, and subscribers never share
a mutable object: each gets its own copy of the bytes. A slow one skips to the newest value, as today. An
end doesn't replace a value that wasn't collected yet: the value comes first, then the end.

The feeder thread of each subscriber goes: 1,000 blocking subscribers of one atom use one thread instead
of 1,000. A callback subscription keeps the thread that runs its callbacks. The cost: a codec or
transformer that is slow, because it calls a key service for example, can hold `next` past its timeout. It
also runs in the caller's context now: its transaction, security context and interrupt status.

### Journals

The reader follows the journal's end. It doesn't look for the end itself: **the first subscriber whose own
read finds nothing more hands the reader its position**, and the reader goes on from there. So a journal with
one subscriber needs no extra `readLast`, which on some backends scans the whole journal. What the reader
reads goes into a short run in memory: the position it starts at, and the entries after it.

A subscriber keeps its own position, thread and queue, as today:

1. If its position is the run's start or one of its entries, it goes on from there. That includes the
   reader's own position when the run is empty, which is the usual case: then there is nothing to read.
2. Otherwise it reads the backend itself, from its own position, until it has caught up or its position is
   in the run.
3. Then it waits until the reader publishes something, and looks again. It notes the reader's count of
   publications **before** steps 1 and 2, and waits only if that hasn't changed. Otherwise a batch that came
   in between would go unnoticed.

**When the positions differ.** A subscriber and the reader can stand at different IDs although neither has
anything to read: `readLast` leaves out entries whose TTL has run out, so a client may resume after an entry
that the reader never saw. On a quiet journal the two would never meet, and each such subscriber would poll
for itself. So `JournalSpi` gets an optional method that compares two IDs:

- A subscriber at or past the start of the run takes the entries after its own position, and one past the
  reader's position waits for the reader.
- One that is behind and still reads nothing looks again after the interval, as today, until the next
  append. The entries in between have expired, or a replica lags, and it can't tell which.

The method must order IDs exactly as that backend's `readAfter` does. For Cassandra that is the order of
`TIMEUUID`, which neither the text nor `UUID.compareTo` gives; MongoDB and DynamoDB compare the text; Redis
compares two numbers; the others one.

The method also rejects an ID that isn't in the backend's format, so `subscribeAfter` throws
`IllegalArgumentException` at once, as rule 8 of the journal contract wants. A backend without the method
works too, but all of its subscribers that differ look again after the interval.

- **Memory.** An entry is dropped from the run after 5 seconds, or when the run exceeds 1 MB, but in that case
  not the newest. The reader wakes for this without reading. So a quiet journal holds nothing, and an entry
  isn't served from memory long after its TTL. Clew keeps 4 MB for each event name, also for clients that
  return; with thousands of journals that would be too much. What one read returns is up to the backend.
  PostgreSQL returns everything after the position today, and gets a limit of 1,000 entries a read.
- **Completion.** When the journal is complete, the reader reads on until a read is empty, and only then
  publishes that it is complete. A subscriber reports `Completed` after the last entry. The run stays for
  the subscribers that this ends, so they don't all go to the backend for the last entries; one whose
  position isn't in it reads the backend to its end first.
- **Errors that look like an end.** NATS and Hazelcast turn some errors into an empty read today, which would
  now end every subscriber too early. They throw instead, as part of this work. NATS also takes a slow
  answer for the end, and its client reports both the same way. So it asks for the last sequence of the
  journal's subject first: nothing newer means an empty read, and a read that stops before it fails.

### How a subscription ends

- **Deleted:** the notification ends every subscriber of the key, as today.
- **Expired:** the reader finds nothing at the key. It gives up the key at once, waits up to 250 ms for a
  deletion notice as `FeederSupport` does today, and then ends its subscribers with `Expired`. Subscribers
  that registered after that read began are not ended by it: they go to the key's next reader.
- **What was already queued** for a subscriber comes before any end, as today. After `Expired` or `Deleted` it
  takes nothing more from the run.
- **Cancel and shutdown** wake the subscriber at once. They never wait for a read.

### When the backend is down

The reader logs a warning once, and tries again after 1 second, then after 2, 4, and at most 5 seconds. A
notification doesn't shorten the wait, but a new subscriber does. Meanwhile `next` returns `Timeout` and
callbacks stay quiet. A subscriber that reads for itself behaves the same.

**After 30 seconds without a successful read, the subscribers end with `Errored`.** The time runs from the
first read that failed, or from the moment the subscriber registered if that was later. So a short outage goes
unnoticed, and nobody waits forever on a dropped table or a revoked permission.

This is a **change in behavior**: today a single failed read ends the subscription. A value that can't be
decoded still does so at once, and the calls that open a subscription still throw. Clew never gives up, but
its clients see heartbeats; Substrate's callers would see nothing.

A read by the reader that never returns blocks its key, also for new subscribers, until the backend
client's own timeout ends it. Other keys go on. The operating guide says to set one.

## Settings

The reader waits `substrate.atom.subscription.poll-interval`, `substrate.journal.subscription.poll-interval`
or `substrate.mailbox.subscription.poll-interval`, which exist already. One setting is new:

| Property | Default | |
|---|---|---|
| `substrate.subscription.error-after` | `30s` | how long reads may keep failing before subscriptions end with `Errored`; 0 ends them at the first failure, as today |

A longer interval also delays `Expired`, and every change on a backend without a notifier. It is the way to
save reads when most keys have one subscriber.

## What it saves

| Load on one node | Today | Then |
|---|---|---|
| 1,000 idle subscribers of one journal | about 2,000 reads a second | 2 reads a second |
| One append to it | about 2,000 reads | about 2 reads |
| 1,000 idle blocking subscribers of one atom | about 1,000 reads a second, 1,000 threads | 1 read a second, 1 thread |
| The same with callbacks | about 1,000 reads a second, 2,000 threads | 1 read a second, 1,001 threads |
| 10,000 atoms with one subscriber each | about 10,000 reads a second | **the same** |

Calculated, not measured. A journal takes two calls: one for new entries, one for completion.

## With the journal contract

This doesn't wait for the journal contract, a separate design that is not published yet. It brings forward the
check of an ID's format and the end of the hidden errors. Two things meet:

- Rule 9 of the contract says that an error while a subscription is reading ends it with `Errored`. It
  changes to match "When the backend is down" above.
- Once journals have a token, a reader belongs to a key and its token, so a subscriber of an old journal
  never shares the reader of a new one with the same name.

## Tests

- With a clock and an SPI that the test controls: a change while a subscriber joins, a snapshot newer than
  the last read, notifications in a burst, an outage that ends in time and one that doesn't, a key
  created again while an old subscriber hasn't collected its end, a batch that arrives between a
  subscriber's own read and its wait, and the last subscriber leaving while another joins.
- Each way of leaving, an interrupt included, ends the reader.
- Journals: subscribers that are fast, slow, far behind and joining at any moment, with a concurrent
  producer and a `complete` at the end. Each gets every entry once, in order, and then `Completed`.
- A client that resumes after an expired entry on a quiet journal causes no reads of its own.
- Many journals with a slow subscriber each keep their runs within the limits.
- A deletion, an expiry and a completion while a subscriber registers during the read that finds it: the
  late subscriber goes on with a new reader.
- The order of IDs, against each backend's own `readAfter`.
- The existing suites pass unchanged, except where they expect `Errored` for a failed read.
- Measurements on Redis and PostgreSQL, before and after each step: reads, threads, memory, and the delay of
  a change. Always for both loads: many subscribers of one key, and many keys with one subscriber each, idle
  and busy, and for the second also opening subscriptions and resuming after an expired entry. For the second, reads must not rise, and a rise in memory or delay is reported before merging.

## Order of work

Each step is its own pull request.

1. The shared reader and its use by journals, with the outage behavior and its setting, the comparison of
   IDs, the errors that NATS and Hazelcast hide, and PostgreSQL's limit. Journals come first
   because shared streams, such as announcements, are journals.
2. Atoms and mailboxes.
3. The documentation of capacity and settings.

Proposed release: with the first one after 0.13.0. The storage format doesn't change, so nodes can be
upgraded one at a time.

## Left out after review

- **Dropping entries once every subscriber has them.** The 5 seconds and 1 MB bound the run already, and
  keeping track of who has what is easy to get wrong.
- **Moving a new subscriber forward to the reader's position.** It could skip an entry appended just after
  `subscribe` returned.
- **A limit on how many subscribers read for themselves at once**, as Clew has. Today every subscriber reads
  every second without a limit, so this is already less; and a limit would slow down backends that serve
  many reads at once. It can be added if measurements ask for it.

## Later

Many keys with one subscriber each cost as many reads as today, unless the interval is raised. If the measurements or an application show
that this matters, readers can be given a shared step that reads several keys in one call, through an
optional SPI method whose default reads them one by one. Nothing else in this design changes for it.

## Left to the builder

Class names, batch sizes, log messages, how the run is stored, and whether `FeederSupport` is changed or
replaced.
