# Hazelcast

`substrate-hazelcast` stores all three primitives in a Hazelcast cluster and carries
notifications on a Hazelcast topic. It suits applications that already embed Hazelcast or connect
to a Hazelcast cluster.

```xml
<dependency>
    <groupId>org.jwcarman.substrate</groupId>
    <artifactId>substrate-hazelcast</artifactId>
</dependency>
```

## What it needs

- **A `HazelcastInstance` bean** — a member or a client. Spring Boot creates one when Hazelcast
  is on the classpath and configured; or define your own.
- **`substrate-hazelcast` on the class path of every member.** Members that run inside your
  application have it. If your application is a client of a separate cluster, add the
  `substrate-hazelcast` and `substrate-core` jars, in the same version, to the members. Atom,
  Journal and Mailbox run their operations there.

## How it stores each primitive

| Primitive | Storage |
|---|---|
| Atom | Entries in the `IMap` `substrate-atoms`, each with its own TTL. |
| Journal | One entry per journal in the `IMap` `substrate-journals`, which holds the journal with all its entries. |
| Mailbox | Entries in the `IMap` `substrate-mailbox`, each with its own TTL. |
| Notifier | The `ITopic` `substrate-notify`. |

Data lives in the cluster's memory, so it is as durable as your Hazelcast backup configuration
makes it. Hazelcast expires map entries itself. It counts in whole seconds, so an atom or a mailbox
can last up to two seconds longer than its TTL, but never ends early.

## Journals

Journals keep the whole [lifecycle](../primitives/journal.md#lifecycle-at-a-glance). Every operation
runs on the member that owns the journal, one after the other, and then on its backups. An append
that Hazelcast sends again because a member died is stored once.

A journal lives on one member, and as many others as there are backups, and has to fit in their
memory. When it has more than `substrate.hazelcast.journal.max-entries` entries, the oldest go, in
groups, so there can be up to 255 more. Entries whose TTL has run out are never read. They leave
the memory in such groups too, when something is appended, or with the journal.

When members join or leave, Hazelcast copies a journal as a whole. Meanwhile the journal needs its
memory again, and the member does nothing else for the journals around it: about half a second for
a journal of 1 GB. One of more than 2 GB can't be copied at all. So lower `max-entries` if your
entries are large: 100,000 entries of 20 kB are 2 GB.

### Configuring the map

Substrate configures the map at startup, with one backup. To change that, configure it yourself
under its name, on all members:

```yaml
hazelcast:
  map:
    substrate-journals:
      in-memory-format: OBJECT
      backup-count: 2
```

It needs the in-memory format `OBJECT`, because with any other, each append reads and writes the
whole journal. Eviction, a time to live or an idle time would lose journals. An application that is
a member doesn't start if the map's configuration has one of these problems. A client can't see the
configuration, and only logs a warning that there is one.

### Clocks and network splits

Journals expire by the clock of the member that owns them, so the members' clocks should agree to
within a second.

If the network splits the cluster, both sides go on, and both can append to the same journal. When
they join again, Hazelcast keeps one version of it, and what was appended to the other is lost. If
you can't accept that, set up Hazelcast's split-brain protection for the map: the smaller side then
refuses to use journals.

## Configuration

| Property | Default | Meaning |
|---|---|---|
| `substrate.hazelcast.atom.enabled` | `true` | Serve Atom from Hazelcast. |
| `substrate.hazelcast.atom.prefix` | `substrate:atom:` | Key prefix for atoms. |
| `substrate.hazelcast.atom.map-name` | `substrate-atoms` | The map holding atoms. |
| `substrate.hazelcast.journal.enabled` | `true` | Serve Journal from Hazelcast. |
| `substrate.hazelcast.journal.prefix` | `substrate:journal:` | Key prefix for journals. |
| `substrate.hazelcast.journal.map-name` | `substrate-journals` | The map holding journals. |
| `substrate.hazelcast.journal.max-entries` | `100000` | How many entries to keep of each journal; the oldest go first. |
| `substrate.hazelcast.mailbox.enabled` | `true` | Serve Mailbox from Hazelcast. |
| `substrate.hazelcast.mailbox.prefix` | `substrate:mailbox:` | Key prefix for mailboxes. |
| `substrate.hazelcast.mailbox.map-name` | `substrate-mailbox` | The map holding mailboxes. |
| `substrate.hazelcast.mailbox.default-ttl` | `5m` | Not used; each mailbox's TTL comes from `create`. |
| `substrate.hazelcast.notifier.enabled` | `true` | Use a Hazelcast topic as the notifier. |
| `substrate.hazelcast.notifier.topic-name` | `substrate-notify` | The topic. |

## Local development

The simplest setup is an embedded member in each application instance, which Spring Boot
creates from a `hazelcast.yaml` on the classpath. Instances on the same network find each other
and form a cluster. To use a separate cluster, run a member in Docker and configure your
application as a Hazelcast client. The member needs the jars named above.
