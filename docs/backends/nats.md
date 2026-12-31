# NATS

`substrate-nats` stores all three primitives in NATS JetStream and carries notifications on a
core NATS subject. It suits applications that already run NATS with JetStream.

```xml
<dependency>
    <groupId>org.jwcarman.substrate</groupId>
    <artifactId>substrate-nats</artifactId>
</dependency>
```

## What it needs

- **An `io.nats.client.Connection` bean.** Spring Boot does not create one; define it yourself:

    ```java
    @Bean(destroyMethod = "close")
    Connection natsConnection() throws IOException, InterruptedException {
      return Nats.connect("nats://localhost:4222");
    }
    ```

- **JetStream enabled on the server** (`nats-server -js`), with permission to create key-value
  buckets, and to create, update, inspect and purge a stream, read its messages, and create and
  delete consumers on it.
- **NATS Server 2.11 or later,** for journals. Older servers ignore the TTL of a message, so an
  application with journals doesn't start on them.

## How it stores each primitive

| Primitive | Storage |
|---|---|
| Atom | Keys in the key-value bucket `substrate-atoms`. Compare-and-set uses the key's revision. |
| Journal | One JetStream stream, `substrate-journals`, shared by every journal; each journal is a subject under `substrate.journals.substrate-journals.`, where the second part is the stream's name. The last message on it tells whether the journal lives and is completed. |
| Mailbox | Keys in the key-value bucket `substrate-mailbox`. |
| Notifier | The core NATS subject `substrate.notifications`. |

The buckets and the stream are created at startup if they don't exist. In journal subjects, every
character but ASCII letters, digits, `-` and `_` is written as `%` and its hexadecimal code, so each
name has a subject of its own. In key-value keys, both colons and dots become dashes, so atom or mailbox
names that differ only by `:`, `.` or `-` share a key.

## TTLs are per bucket, not per call

!!! warning "The TTL you pass is not used"
    NATS key-value buckets have one maximum age for every key. Atoms and mailboxes on this backend
    live for their bucket's age — `substrate.nats.atom.default-ttl` and
    `substrate.nats.mailbox.default-ttl`, both 5 minutes by default — no matter what TTL `create`,
    `set` or `touch` is given. Every write and every `touch` starts the age again.

    Set the bucket age to the lifetime you need. The bucket is created with that age the first
    time; changing the property later does not change an existing bucket — update or recreate the
    bucket with the NATS CLI.

Journals are different: each keeps the inactivity, entry and retention TTLs that it is given, and
the rest of the [Journal lifecycle](../primitives/journal.md#lifecycle-at-a-glance). NATS removes
messages whose TTL has run out, and Substrate's sweeper removes what is left of ended journals.

## Replicas and limits of the journal stream

Substrate creates the stream with one replica, in file storage. In a cluster, give it more:

```bash
nats stream edit substrate-journals --replicas 3
```

Substrate keeps that, as it keeps everything that journals don't depend on. You can also create the
stream yourself before the first start, with the subject `substrate.journals.substrate-journals.>`.

At each start, Substrate sets what journals do depend on: the subject, the number of messages per
subject from `substrate.nats.journal.max-messages`, no maximum age or number of messages for the
whole stream, message TTLs, and no direct reads, which could come from a replica that is behind. It
doesn't touch a maximum size in bytes. If you set one, NATS removes the oldest messages of all
journals when it is reached, and a quiet journal can disappear.

## Configuration

| Property | Default | Meaning |
|---|---|---|
| `substrate.nats.atom.enabled` | `true` | Serve Atom from NATS. |
| `substrate.nats.atom.prefix` | `substrate:atom:` | Key prefix for atoms. |
| `substrate.nats.atom.bucket-name` | `substrate-atoms` | The key-value bucket for atoms. |
| `substrate.nats.atom.default-ttl` | `5m` | The atom bucket's maximum age — the lifetime of every atom. |
| `substrate.nats.journal.enabled` | `true` | Serve Journal from NATS. |
| `substrate.nats.journal.prefix` | `substrate:journal:` | What the names of journals begin with. |
| `substrate.nats.journal.stream-name` | `substrate-journals` | The stream holding every journal. It is part of the subjects, so applications with streams of their own don't meet. |
| `substrate.nats.journal.max-messages` | `100000` | How many messages NATS keeps of each journal; the oldest go first. The creation and the completion of a journal take one each. |
| `substrate.nats.journal.fetch-timeout` | `2s` | How long a message that NATS has may take to arrive before the read has failed. |
| `substrate.nats.journal.tail-batch-size` | `100` | Messages requested per pull when reading. |
| `substrate.nats.mailbox.enabled` | `true` | Serve Mailbox from NATS. |
| `substrate.nats.mailbox.prefix` | `substrate:mailbox:` | Key prefix for mailboxes. |
| `substrate.nats.mailbox.bucket-name` | `substrate-mailbox` | The key-value bucket for mailboxes. |
| `substrate.nats.mailbox.default-ttl` | `5m` | The mailbox bucket's maximum age — the lifetime of every mailbox. |
| `substrate.nats.notifier.enabled` | `true` | Use a NATS subject as the notifier. |
| `substrate.nats.notifier.subject` | `substrate.notifications` | The subject. |

## Behaviour to know

- **Appends to one journal take turns.** An append waits until NATS has confirmed the one before,
  because entries are visible in the order of their IDs. Different journals don't wait for each other.
  With several nodes appending to one journal at once, NATS refuses the slower ones, and they try
  again.
- **An entry can be stored although `append` throws.** That happens when NATS stored it but its
  answer was lost. Appending it again stores it twice, with two IDs. If that matters, put an ID of
  your own into the entry.
- **Longer reads use a consumer.** A subscriber that keeps up reads the newest messages directly. One
  that is more than 8 messages behind reads through a short-lived pull consumer, 1,000 messages at a
  time.
- **The servers of a cluster need clocks that agree.** TTLs go by the clock of the server that leads
  the stream. When another takes over, they can be off by as much as the two clocks differ.
- **Don't delete the stream to clean up.** Its sequences are the IDs of entries, and a new stream
  begins again at 1. To remove everything, use `nats stream purge substrate-journals`.
- **Trimming is silent.** A subscriber resuming with `subscribeAfter` from an entry that has been
  removed by `max-messages` receives what remains, with no indication of the gap.
- **Core NATS notifications are at-most-once.** A node that is disconnected misses them; its
  subscriptions catch up at the next [poll interval](../reference/configuration.md#how-often-subscriptions-read).

## Local development

```bash
docker run -p 4222:4222 nats:latest -js
```
