# MongoDB

`substrate-mongodb` stores all three primitives in MongoDB collections. It has no notifier of its
own; see [Notifiers](index.md#notifiers).

```xml
<dependency>
    <groupId>org.jwcarman.substrate</groupId>
    <artifactId>substrate-mongodb</artifactId>
</dependency>
```

## What it needs

- **A `MongoTemplate` bean**, which Spring Boot creates from `spring.data.mongodb.*`
  (`substrate-mongodb` brings `spring-boot-starter-data-mongodb`).
- **Permission to create indexes** on its collections.
- **MongoDB 4.4 or later**, by the features that journals use. Substrate's tests run against
  MongoDB 7.

A standalone server is enough. Only a replica set keeps your data when a server is lost.

## How it stores each primitive

| Primitive | Storage |
|---|---|
| Atom | One document per atom in `substrate_atom`, with an `expireAt` date. |
| Journal | One document per journal in `substrate_journals`, which also holds the journal's newest entries. Older entries have a document each in `substrate_journals_entries`. |
| Mailbox | One document per mailbox in `substrate_mailbox`, with an `expireAt` date. |

At startup, Substrate creates the indexes that it needs: one on each collection, besides MongoDB's
own.

## Journals

Journals keep the whole [lifecycle](../primitives/journal.md#lifecycle-at-a-glance). An append is
one atomic update of the journal's document, so it needs no transaction. Appends to one journal
therefore wait for each other, while different journals don't. An append that the driver sends again
after a network error is stored once.

Once a journal's document holds 64 entries, or 1 MB, they move to the other collection. The append
that moves them takes a little longer than the others.

An entry has to fit into the journal's document, and MongoDB's limit is 16 MB: **keep entries below
14 MB**. A journal can have any number of entries.

### Outages and network splits

Writes are confirmed by a majority of the replica set, and only what a majority has is read, whatever
your connection string says. So what `append` returned an ID for survives the loss of the primary. While
a new one is elected, the driver tries again; if that takes longer than its timeouts, the call
throws. An append that throws may or may not have been stored.

If there is a primary but too few members to make a majority, for example because one of two members
with an arbiter is down, a write waits until the others are back. Set `wtimeoutMS` in the connection
string to limit that: the call then throws.

Journals expire by the primary's clock, so the clocks of the members should agree to within a second.
If the network cuts off a primary, those who still reach only that one can, for a few seconds, miss
what the others do: for example, they may see an active journal as expired.

### Transactions

Journals don't take part in your transactions, such as those of `@Transactional` methods with a
`MongoTransactionManager`. What is appended
in one stays when it rolls back.

## Expiry

MongoDB deletes expired atoms, mailboxes and older journal entries itself, through its TTL monitor,
which runs about once a minute. Reads treat them as expired before that, but an expired atom's name
stays taken until then: `create` on it throws `AtomAlreadyExistsException`. The name of an expired
journal is free at once.

Ended journals are deleted by Substrate's [sweeper](../guides/operating.md#sweeping). Keep the
journal's enabled: without it, they stay in the database. A small record of each stays for an hour
longer.

## Configuration

| Property | Default | Meaning |
|---|---|---|
| `substrate.mongodb.atom.enabled` | `true` | Serve Atom from MongoDB. |
| `substrate.mongodb.atom.prefix` | `substrate:atom:` | Key prefix for atoms. |
| `substrate.mongodb.atom.collection-name` | `substrate_atom` | The atom collection. |
| `substrate.mongodb.journal.enabled` | `true` | Serve Journal from MongoDB. |
| `substrate.mongodb.journal.prefix` | `substrate:journal:` | Key prefix for journals. |
| `substrate.mongodb.journal.collection-name` | `substrate_journals` | The collection for journals. Their older entries go to one with this name and `_entries`. |
| `substrate.mongodb.mailbox.enabled` | `true` | Serve Mailbox from MongoDB. |
| `substrate.mongodb.mailbox.prefix` | `substrate:mailbox:` | Key prefix for mailboxes. |
| `substrate.mongodb.mailbox.collection-name` | `substrate_mailbox` | The mailbox collection. |
| `substrate.mongodb.mailbox.default-ttl` | `5m` | Not used; each mailbox's TTL comes from `create`. |

## Local development

```bash
docker run -p 27017:27017 mongo:7
```

```yaml
spring:
  data:
    mongodb:
      uri: mongodb://localhost:27017/app
```
