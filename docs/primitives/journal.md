# Journal

A Journal is an ordered, append-only stream. Producers on any node append entries; consumers on
any node read them in order, either from now, from the last few entries, or from an entry they
saw earlier. A journal can be marked complete, after which it stays readable for a while and then
goes away.

Use a Journal when every change matters and order matters:

- progress or status updates for a long-running task;
- an event feed for one order, document or conversation;
- the backing store for a resumable stream, such as Server-Sent Events with `Last-Event-ID`.

When only the latest value matters, use an [Atom](atom.md).

## Creating and connecting

```java
import java.time.Duration;
import org.jwcarman.substrate.journal.Journal;
import org.jwcarman.substrate.journal.JournalFactory;

@Autowired JournalFactory journals;

Journal<OrderEvent> events =
    journals.create("order-events:" + orderId, OrderEvent.class, Duration.ofHours(1));

// Elsewhere:
Journal<OrderEvent> same = journals.connect("order-events:" + orderId, OrderEvent.class);
```

The `Duration` given to `create` is the *inactivity TTL*: if nothing is appended for that long,
the journal expires. It must be greater than zero and at most
`substrate.journal.max-inactivity-ttl` (24 hours by default).

`create` throws `JournalAlreadyExistsException` if the name is taken; a `connect` handle throws
`JournalNotFoundException` on first use if it isn't. See
[Creating and connecting](../concepts/index.md#creating-and-connecting).

## Appending

```java
String id = events.append(new OrderEvent("shipped"), Duration.ofDays(1));
```

`append` stores the entry, resets the journal's inactivity timer, notifies subscribers on every
node, and returns the entry's ID. Within a journal, each ID is greater than the IDs of entries
appended before it, so IDs work as checkpoints. Their format depends on the backend; treat them
as opaque strings.

The `Duration` is the *entry TTL*: how long this entry is kept. `Duration.ZERO` means no TTL of
its own. It may not be negative or exceed `substrate.journal.max-entry-ttl` (7 days by default).
DynamoDB doesn't enforce it yet.

Any number of nodes may append to the same journal at once. On PostgreSQL, Redis, NATS, Hazelcast and
the in-memory backend, entries become visible in the order of their IDs. On MongoDB, DynamoDB and
Cassandra they may not, as [Ordering with concurrent
appenders](#ordering-with-concurrent-appenders) explains.

`append` throws:

- `JournalCompletedException` once the journal has been completed;
- `JournalExpiredException` once it has expired or been deleted.

## Reading

There are three ways to subscribe. All of them deliver the entries from their starting point
onward, in ID order, then keep delivering new entries as they are appended — subject to the
[limits below](#ordering-with-concurrent-appenders).

| Method | Starts with |
|---|---|
| `subscribe()` | The next entry appended after you subscribe. Nothing already in the journal is replayed. |
| `subscribeLast(int count)` | The last `count` entries still retained, then new ones. |
| `subscribeAfter(String afterId)` | Every retained entry after `afterId`, then new ones. |

```java
import java.time.Duration;
import org.jwcarman.substrate.BlockingSubscription;
import org.jwcarman.substrate.NextResult;
import org.jwcarman.substrate.journal.JournalEntry;

try (BlockingSubscription<JournalEntry<OrderEvent>> sub = events.subscribeLast(20)) {
  while (sub.isActive()) {
    switch (sub.next(Duration.ofSeconds(15))) {
      case NextResult.Value<JournalEntry<OrderEvent>>(var entry) -> send(entry.id(), entry.data());
      case NextResult.Timeout<JournalEntry<OrderEvent>> _ -> sendKeepAlive();
      case NextResult.Completed<JournalEntry<OrderEvent>> _ -> sendDone();
      case NextResult.Expired<JournalEntry<OrderEvent>> _ -> sendGone();
      case NextResult.Deleted<JournalEntry<OrderEvent>> _ -> sendGone();
      case NextResult.Errored<JournalEntry<OrderEvent>>(var cause) -> log.error("failed", cause);
      case NextResult.Cancelled<JournalEntry<OrderEvent>> _ -> {}
    }
  }
}
```

Each entry arrives as a [`JournalEntry<T>`](../concepts/index.md#journal-entries) with its ID,
the journal's key, the payload and the time it was appended. Each method also has callback
forms: the same name with a `Subscriber`, or the name ending in `With` and a
`SubscriberConfig` customizer:

```java
// Since 0.13.0. In 0.12.0:
// events.subscribeAfter(lastEventId, (SubscriberConfig<JournalEntry<OrderEvent>> cfg) -> cfg...)
Subscription sub = events.subscribeAfterWith(lastEventId, cfg -> cfg
    .onNext(entry -> send(entry.id(), entry.data()))
    .onCompleted(this::sendDone)
    .onExpired(this::sendGone));
```

### Resuming after a disconnect

Save the ID of the last entry you processed. To resume, pass it to `subscribeAfter`; you receive
the entries after it, then live ones.

```java
// The client reconnects with the ID of the last event it received.
var sub = (lastEventId == null) ? events.subscribeLast(50) : events.subscribeAfter(lastEventId);
```

`subscribeAfter` can only replay what the backend still holds. Entries whose TTL has run out,
or that the backend trimmed to stay under its length limit, are gone, and the subscription does
not tell you that something was skipped. Size entry TTLs and length limits for the longest
reconnect you need to survive. Pass only IDs that this journal returned: `subscribeAfter` throws
`IllegalArgumentException` for one that isn't in the backend's format.

### Backpressure

Each subscription keeps a bounded queue of entries read from the backend but not yet taken by
`next` (`substrate.journal.subscription.queue-capacity`, 1024 by default). When a consumer falls
behind and its queue fills, that subscription stops reading from the backend until the consumer
catches up. Nothing is dropped, and other subscriptions are unaffected. A consumer that stops
calling `next` altogether holds its thread until the subscription is cancelled or closed.

### Many subscribers

Subscribers to the same journal on one node share its reads, so an announcement channel with
thousands of listeners costs the backend no more than one with a single listener. See
[What each subscription costs](../guides/operating.md#what-each-subscription-costs).

### No consumer groups

Every subscriber gets every entry. A Journal doesn't share entries out among workers: it has no
consumer groups, no acknowledgements and no redelivery, and it doesn't remember how far a
subscriber has read. Each consumer saves its own position and resumes with `subscribeAfter`.

To have each entry handled by one worker, use a queue made for it, such as Kafka, RabbitMQ or SQS.

## Completing

```java
events.complete(Duration.ofMinutes(10));
```

`complete` closes the journal to new entries. Existing entries stay readable for the *retention
TTL* you pass, then the journal expires. `Duration.ZERO` means retain with no TTL; the maximum is
`substrate.journal.max-retention-ttl` (30 days by default).

Subscribers see completion after they have read what remains: each one receives the remaining
entries, then `Completed`. A subscription opened on an already completed journal does the same —
`subscribeLast(20)` on a finished journal delivers up to 20 entries and then `Completed`.

Completing is the clean way to end a stream. Consumers can tell "the producer finished"
(`Completed`) from "the journal timed out" (`Expired`) and "someone removed it" (`Deleted`).

## Deleting

```java
events.delete();
```

`delete` removes the journal and all its entries at once, in any state, and notifies subscribers,
which end with `Deleted`. A subscriber that misses the notification ends with `Expired` on
PostgreSQL, Redis, NATS and the in-memory backend; on the others it keeps waiting, because its next read finds
nothing. Deleting a journal that doesn't exist does nothing.

## Using a name again

Once a journal has expired or been deleted, `create` can use its name for a new one. On PostgreSQL, Redis, NATS and
the in-memory backend, whoever held the old journal still holds the old one:

- Its handles throw `JournalExpiredException`. They never write to, read, complete or delete the new
  journal. Call `connect` again to reach it.
- Its subscriptions end with `Expired` or `Deleted`, and never deliver an entry of the new journal.
- The new journal's IDs are greater than those of the old one, so a client that resumes with an old ID
  gets every entry of the new journal.

On the other backends, a handle goes by the name alone and reaches whichever journal has it.

## Lifecycle at a glance

| State | `append` | Subscriptions | Ends when |
|---|---|---|---|
| Active | accepted; resets the inactivity TTL | deliver entries | `complete`, inactivity TTL, `delete` |
| Completed | throws `JournalCompletedException` | drain, then `Completed` | retention TTL, `delete` |
| Expired or deleted | throws `JournalExpiredException` | end with `Expired` or `Deleted` | — |

## How backends differ

!!! warning "The full lifecycle is enforced only by PostgreSQL, Redis, NATS, Hazelcast and the in-memory backend"
    The behaviour described above — name collisions on `create`, the inactivity TTL, rejecting
    `append` after `complete`, and ending subscriptions with `Expired` — is the Journal contract.
    PostgreSQL, Redis, NATS, Hazelcast and the in-memory backend implement all of it. The other backends
    store and replay entries in order and support `complete` and `delete`, but enforce less of the lifecycle. If
    your code relies on one of these behaviours, check this table for your backend.

    Redis, NATS and Hazelcast do so since 0.13.0. In 0.12.0 only PostgreSQL and the in-memory
    backend do.

| Backend | `create` on a taken name | Inactivity TTL | `append` after `complete` | Entry TTL | Retention TTL | Expired or deleted journal |
|---|---|---|---|---|---|---|
| In-memory, [PostgreSQL](../backends/postgresql.md), [Redis](../backends/redis.md), [NATS](../backends/nats.md), [Hazelcast](../backends/hazelcast.md) | throws | enforced | throws | per entry | enforced | throws, and ends subscriptions |
| [MongoDB](../backends/mongodb.md) | not checked | not enforced | accepted | per entry | completion marker only | reads as empty |
| [DynamoDB](../backends/dynamodb.md) | not checked | not enforced | accepted | stored but not enforced | completion marker only | reads as empty |
| [Cassandra](../backends/cassandra.md) | not checked | not enforced | accepted | per entry | completion marker only | reads as empty |

What the differences mean in practice on the backends other than PostgreSQL, Redis, NATS, Hazelcast and in-memory:

- A journal exists in storage only once something has been appended. Until then every operation on a
  `connect` handle but `delete` throws `JournalNotFoundException`, so append the first entry through the
  handle from `create`. A consumer that waits for the journal should use `subscribeLast` once it is
  there: `subscribe` would skip that first entry.
- A journal never times out for inactivity. Producers that may die should `complete` or `delete`
  explicitly, and consumers should bound how long they wait.
- A subscriber on a deleted or expired journal keeps receiving `Timeout` rather than `Expired`,
  unless the deletion notification reaches it (`Deleted`). Bound such loops by time or by your
  own end-of-stream entry.
- Calling `complete` once is the producer's responsibility; nothing stops a late `append`, but
  subscribers that have already drained and completed will not see it.

## Ordering with concurrent appenders

Subscribers read entries in ID order and remember the last ID they delivered. That is exact when
entries become visible in the order of their IDs, which holds on PostgreSQL, Redis, NATS, Hazelcast
and the in-memory backend.

On the other backends an ID can be lower than one already visible:

- **MongoDB and DynamoDB** generate the ID on the appending node, from its clock.
- **Cassandra** uses a time-based UUID the same way.

With one appender per journal, which is the usual shape (one job, one producer), none of this
matters. With several nodes appending to the same journal at the same moment, a subscriber can
move past an entry that becomes visible a moment later with a lower ID, and never receive it. If you
need concurrent appenders with no gaps, use PostgreSQL, Redis, NATS or Hazelcast.

## Methods

| Method | Does |
|---|---|
| `String append(T data, Duration ttl)` | Appends an entry; returns its ID. |
| `void complete(Duration retentionTtl)` | Closes the journal to appends; keeps it readable for `retentionTtl`. |
| `void delete()` | Removes the journal and its entries; safe to repeat. |
| `BlockingSubscription<JournalEntry<T>> subscribe()` | Reads entries appended from now on. |
| `BlockingSubscription<JournalEntry<T>> subscribeLast(int count)` | Replays the last `count` entries, then reads on. |
| `BlockingSubscription<JournalEntry<T>> subscribeAfter(String afterId)` | Replays entries after `afterId`, then reads on. |
| `subscribe`, `subscribeLast`, `subscribeAfter` with a `Subscriber`, and `subscribeWith`, `subscribeLastWith`, `subscribeAfterWith` with a `SubscriberConfig` customizer | The callback forms. |
| `String key()` | The backend key. |

## Example: progress for a background job

The node running the job appends progress and completes the journal when it finishes. Any node
can serve a client that asks how the job is going, including after a reconnect.

```java
// The worker.
Journal<Progress> progress =
    journals.create("job:" + jobId, Progress.class, Duration.ofMinutes(15));
for (Step step : steps) {
  step.run();
  progress.append(new Progress(step.name(), step.percent()), Duration.ofHours(1));
}
progress.complete(Duration.ofMinutes(30));
```

```java
// A web node, streaming to a client.
Journal<Progress> progress = journals.connect("job:" + jobId, Progress.class);
try (var sub = lastSeen == null ? progress.subscribeLast(100) : progress.subscribeAfter(lastSeen)) {
  while (sub.isActive()) {
    if (sub.next(Duration.ofSeconds(15)) instanceof NextResult.Value<JournalEntry<Progress>>(var entry)) {
      emit(entry.id(), entry.data());
    }
  }
}
```

On PostgreSQL, Redis, NATS and the in-memory backend, the inactivity TTL also catches a worker that dies
mid-job: if no progress is appended for 15 minutes, the journal expires and every client sees
`Expired` instead of waiting forever. The other backends don't enforce the inactivity TTL (see
[How backends differ](#how-backends-differ)); there, give the client its own deadline.
