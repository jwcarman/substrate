# Operating in Production

This page covers what Substrate does at run time — the threads and queries it creates, how it
cleans up, how it fails and how it shuts down — so you can size and watch it.

## What each subscription costs

Subscriptions read when a notification arrives and, regardless, **once every poll interval**, one
second by default. All of a node's subscriptions to the same atom, journal or mailbox share those
reads:

| | Backend reads when idle | Virtual threads |
|---|---|---|
| Atom, Mailbox | one per interval **for each atom or mailbox on each node** | one for each atom or mailbox |
| Journal | two small ones per interval **for each journal on each node** | one for each journal, and one for each subscription |

A callback subscription has one more virtual thread, which calls your `Subscriber`.

A thousand idle subscribers to one atom on a node therefore cost about one read per second. A
thousand atoms with one subscriber each cost about a thousand, and a thousand journals about two
thousand. Size the backend — and, for PostgreSQL, the connection pool — for your peak, or raise the
interval.

### How atom and mailbox subscriptions share reads

One *reader* for each atom or mailbox on a node reads the current value and hands it to every
subscription that hasn't had it yet. Each new subscription causes one read, so that it starts with
the current value; subscriptions opened at the same moment can share it.

A value is decoded on the thread that calls `next`, or on the callback's own thread, and once for
each subscription. A slow codec or
[payload transformer](encryption.md) therefore holds up only its own subscription, and one that
fails ends only its own. The time it takes isn't part of the timeout you pass to `next`.

### How journal subscriptions share reads

One *reader* for each journal on a node reads what is new, and keeps the entries of the last five
seconds, up to about 1 MB, for its subscribers. A subscriber that is further behind than that reads
the backend itself until it has caught up, so a slow one holds up nobody else. Because of those few
seconds, a subscriber can still receive an entry shortly after the entry's TTL has run out.

Opening a subscription costs one or two reads of its own, and the first subscription to a journal
one more.

Close subscriptions you no longer need. `BlockingSubscription` is `AutoCloseable`, so
try-with-resources does it for you; a callback `Subscription` needs an explicit `cancel()`.

Writes cost one or two backend operations each, plus one notification.

## Choosing a poll interval

`substrate.atom.subscription.poll-interval`, `substrate.journal.subscription.poll-interval` and
`substrate.mailbox.subscription.poll-interval` set how long an idle subscription waits before it
reads again without a notification. Five seconds instead of one cuts the idle reads to a fifth:

```properties
substrate.journal.subscription.poll-interval=5s
```

Changes that are announced by a notification still arrive at once. The interval is the longest
delay for everything else:

- `Expired`, because nothing announces an expiry;
- a change whose notification was lost, for example while a notifier reconnected;
- every change made on another node, if you have **no notifier** that reaches it. MongoDB, DynamoDB,
  Cassandra and etcd need [one from another module](../backends/index.md#notifiers); without it,
  leave the interval short.

## Journal backpressure

Each Journal subscription buffers up to `substrate.journal.subscription.queue-capacity` entries
(1,024 by default) between the backend and the consumer. A consumer that falls behind fills its
buffer, and gets no more entries until there is room. Nothing is dropped, and other subscriptions are
unaffected. Memory per subscription is bounded by the capacity times your entry size.

## TTL ceilings

Every TTL is checked against a ceiling, so a bug cannot create data that lives for a year:

```yaml
substrate:
  atom:
    max-ttl: 24h
  journal:
    max-inactivity-ttl: 24h
    max-entry-ttl: 7d
    max-retention-ttl: 30d
  mailbox:
    max-ttl: 30m
```

These are the defaults. A call over a ceiling throws `IllegalArgumentException`. Raise a ceiling
when the application legitimately needs longer; see [Upper limits](../concepts/index.md#upper-limits).

## Sweeping

Expired data must eventually be deleted from storage. Most backends do it themselves. For the
others, Substrate runs a *sweeper* per primitive on every node: a background virtual thread that
asks the backend to delete expired records in batches.

| Backend | Who deletes expired data |
|---|---|
| PostgreSQL | Substrate's sweeper. Keep it enabled. |
| In-memory | Substrate's sweeper. |
| Redis, Hazelcast, etcd | The store, natively. The sweeper runs and finds nothing to do. |
| NATS, Cassandra | The store, natively, and for journals also Substrate's sweeper. Keep the journal's enabled: without it, entries that have no TTL of their own stay in ended journals. |
| MongoDB | The store, natively, except for ended journals, which Substrate's sweeper deletes. Keep the journal's enabled. |
| DynamoDB | For journals, Substrate's sweeper. Keep it enabled. For atoms and mailboxes, DynamoDB's TTL feature, which you must [enable on their tables](../backends/dynamodb.md#enable-ttl-on-every-table). |

Each tick, a sweeper deletes up to `batch-size` records, and keeps going while batches come back
full, up to 100 batches per tick. The first tick comes one interval plus a random amount of up to
half an interval after startup, so nodes started together don't sweep in step. On PostgreSQL, concurrent sweepers on different nodes
skip each other's rows rather than blocking.

```yaml
substrate:
  atom:
    sweep:
      enabled: true
      interval: 1m
      batch-size: 1000
  journal:
    sweep:
      interval: 1m
  mailbox:
    sweep:
      interval: 1m
```

Expired data is invisible before it is swept: reads treat it as gone the moment its TTL passes.
Sweeping only reclaims space. On PostgreSQL the one visible effect is on names: an expired atom's
name stays taken until it is swept.

Sweep failures are logged as warnings and retried on the next tick.

## When the backend is unavailable

- **Writes and reads** — `set`, `append`, `deliver`, `get` and the rest — throw the exception the
  backend client raised, sometimes wrapped in an `UncheckedIOException` or
  `IllegalStateException`. Handle it as you would any failed call to that store. A write
  notifies other nodes after storing, so a failed notification can make a write throw after the
  data was saved: a retried `append` then stores the entry twice, and a retried `deliver` throws
  `MailboxFullException`.
- **Subscriptions** carry on through a short outage. Reads are tried again after 1, 2 and 4
  seconds, and then every 5, while `next` returns `Timeout`. If they still fail 30 seconds after
  the first failure
  ([`substrate.subscription.error-after`](../reference/configuration.md#when-reads-fail)), the
  subscription ends with `Errored` (or `onError`) carrying the cause. Because reads are only tried
  every few seconds, this can come up to five seconds later. To keep watching, open a new one. For
  a journal, use `subscribeAfter` with the last ID you processed; nothing is missed that the
  backend still holds.
- **Notifiers** reconnect where their client does. Notifications missed meanwhile don't lose
  changes: subscriptions still re-read every
  [poll interval](#choosing-a-poll-interval).

The first failure of an outage is logged at `WARN` with the key; the retries are not.

Give your backend client a timeout. A read that never returns is not a failure, and holds up every
subscription that waits for it.

## Errors in your callbacks

An exception thrown by a `Subscriber` — from `onNext` or any other handler — is logged at `WARN`
and swallowed; the subscription carries on. Handle errors inside your callback if they matter.

## Shutdown

When the Spring context closes, Substrate cancels every open subscription before the web server
begins its graceful shutdown. Blocked `next` calls return `Cancelled`, callback subscriptions get
`onCancelled`, and long-lived responses such as Server-Sent Events streams can finish instead of
holding shutdown open. Subscriptions together get five seconds to stop; after that, shutdown
proceeds anyway and the stragglers are logged.

A callback that is running when its subscription is cancelled is not interrupted. It finishes, and
`onCancelled` follows. If it blocks for long, give it a timeout of its own.

A step already in progress — a backend call that a subscription is waiting for — is allowed to finish rather than
being interrupted, so database connections aren't torn down mid-query.

## Logging and monitoring

Substrate publishes no metrics of its own. What it logs:

| Logger | Level | When |
|---|---|---|
| `…core.autoconfigure.SubstrateAutoConfiguration` | `WARN` | A primitive fell back to the in-memory backend. In a cluster, treat this as a misconfiguration. |
| `…core.subscription.StateReader` | `WARN` / `ERROR` | Reads of an atom or a mailbox started to fail / its reader ended unexpectedly. |
| `…core.subscription.DecodingHandoff` | `WARN` | A value of an atom or a mailbox could not be decoded, which ended one subscription. Names the exception's class only; the subscriber gets all of it. |
| `…core.journal.JournalReader` | `WARN` / `ERROR` | Reads of a journal started to fail / its reader ended unexpectedly. |
| `…core.journal.JournalFollower` | `WARN` | Reads for one Journal subscription started to fail, or it ended with an error. An entry that could not be decoded is named by its ID, with the exception's class only; the subscriber gets all of it. |
| `…core.subscription.CallbackPumpSubscription` | `WARN` | Your callback threw. |
| `…core.notifier.DefaultNotifier` | `WARN` | A notification could not be decoded or a handler failed. |
| `…core.sweep.Sweeper` | `WARN` / `DEBUG` | A sweep failed / how many records a sweep deleted. |
| `…core.lifecycle.ShutdownCoordinator` | `WARN` | Subscriptions did not stop within the shutdown budget. |

(`…` is `org.jwcarman.substrate`.) For capacity, watch your backend's own metrics — operations
per second, connections and storage — which reflect Substrate's load directly.
