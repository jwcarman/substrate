# Cassandra

`substrate-cassandra` stores Atom and Journal in Apache Cassandra. It has no Mailbox and no
notifier; add another module for those (see [Combining modules](index.md#combining-modules)).

```xml
<dependency>
    <groupId>org.jwcarman.substrate</groupId>
    <artifactId>substrate-cassandra</artifactId>
</dependency>
```

## What it needs

- **A `CqlSession` bean connected to a keyspace.** Spring Boot creates one from
  `spring.cassandra.*` (`substrate-cassandra` brings `spring-boot-starter-data-cassandra`). Set
  `spring.cassandra.keyspace-name`; the tables are created in that keyspace.
- **Permission to create tables**, unless you create [the journal tables](#creating-the-journal-tables-yourself) and
  [the atom table](#creating-the-atom-table-yourself) yourself.
  Cassandra 4.1 is what Substrate's tests run against.
- **For journals, clocks that agree** to within a second on the application's nodes and Cassandra's: a journal ends
  by the clock of the node that looks at it, and Cassandra removes rows by its own.

## How it stores each primitive

| Primitive | Storage |
|---|---|
| Atom | One row per atom in `substrate_atoms`, written `USING TTL`. Every write is a lightweight transaction: `IF NOT EXISTS` for create, `IF EXISTS` for set, a token condition for touch and compare-and-set. |
| Journal | One partition per journal in `substrate_journals`, with a row for its state and one for each entry, written `USING TTL`. Every change is a lightweight transaction. Journals with entries that have no TTL are also listed in `substrate_journals_cleanup`. |

With `auto-create-schema` (the default) the tables are created at startup if they don't exist.
Several instances can start at once. But in the first moments after a table is created, using an atom can fail,
because some of Cassandra's nodes don't know the table yet. If your application uses atoms while it starts,
[create the table](#creating-the-atom-table-yourself) before its first deployment, or start one instance first.

## Behaviour to know

- **Expiry is native.** Cassandra drops expired rows itself. After a journal has expired, its entries
  can't be read, but stay stored until their own TTL runs out. Only entries
  [without a TTL](#entries-without-a-ttl) need Substrate's sweeper.
- **TTLs are whole seconds.** Atom TTLs are rounded down to whole seconds, with a minimum of one.
- **Lightweight transactions cost more.** Every atom write is a Paxos round, several times the
  latency of a plain write. Plan for that if atoms are written often.
- **Atoms and journals use a quorum**, whatever consistency your session has by default: `QUORUM` with
  `SERIAL`. A read sees every write that was confirmed before it, from any application node. With three
  copies of the data, one Cassandra node can be down. See [Several data centers](#several-data-centers)
  for a cheaper setting.

## Journals

Journals on Cassandra keep [the whole lifecycle](../primitives/journal.md#lifecycle). This is what it costs.

### Appending

Each append is one lightweight transaction, which takes four exchanges between Cassandra's nodes instead
of one. With `paxos_variant: v2` in `cassandra.yaml` (Cassandra 4.1 and later) it takes two.

**Appends to one journal take turns.** With three nodes on one computer, one journal took some 300 to 900
appends a second, however many threads and application nodes appended. Different journals don't wait for
each other. When several application nodes append to the same journal, single appends can take a second
or two.

If Cassandra can't say in time whether an append went through, Substrate finds out and appends the entry only
if it isn't there. So while a node of Cassandra fails, single appends can take several seconds. After 10 seconds without an answer, `append` throws, and the entry may or may not be there.

### Large and long journals

- **A journal is one partition**, so the usual advice for partitions applies: keep it below some 100 MB.
- **An entry can have up to some 16 MB**, by Cassandra's default limits. Small ones are faster.
- **Give the entries of one journal similar TTLs.** Cassandra keeps expired rows for the table's
  `gc_grace_seconds` (10 days), and gives up on a read that passes more than 100,000 of them. Substrate starts reading
  where entries can still be alive, which it knows from the journal's longest entry TTL. If one entry lives for a
  week, or has no TTL, and 100,000 others live for a minute, reading from the start can fail.

### Entries without a TTL

Entries appended with `Duration.ZERO` live as long as their journal, and Cassandra can't know how
long that is. Substrate's [sweeper](../guides/operating.md#sweeping) deletes them once the journal has
ended. Keep it enabled if you have such entries. If all your entries have a TTL, it finds nothing to do.

`delete` removes the journal and all its entries at once.

### Creating the journal tables yourself

Set `substrate.cassandra.journal.auto-create-schema=false`, and create both tables:

```sql
CREATE TABLE substrate_journals (
  key text, n bigint, kind text, mark uuid, start bigint, last bigint, deadline bigint,
  inactivity bigint, longest bigint, largest int, listed boolean, time bigint, expires bigint,
  data blob, PRIMARY KEY (key, n));

CREATE TABLE substrate_journals_cleanup (
  shard int, key text, start bigint, PRIMARY KEY (shard, key, start))
  WITH gc_grace_seconds = 3600;
```

The application doesn't start if a table or a column is missing. It doesn't check the rest, so keep the types
and the grace period as they are here.

## Creating the atom table yourself

Set `substrate.cassandra.atom.auto-create-schema=false`, and create the table:

```sql
CREATE TABLE substrate_atoms (key text PRIMARY KEY, value blob, "token" text);
```

The application doesn't start if the table or a column is missing.

## Several data centers

By default reads and changes need a majority of all copies of the data, across all data centers. If all
application nodes that use an atom or a journal work with the same data center, a majority of the copies there
is enough, and much faster:

```yaml
spring:
  cassandra:
    request:
      serial-consistency: local-serial
```

Atoms and journals then use `LOCAL_SERIAL` and `LOCAL_QUORUM`. Don't set this if nodes in different data centers
append to one journal or change one atom: entries and changes could be lost.

## Configuration

| Property | Default | Meaning |
|---|---|---|
| `substrate.cassandra.atom.enabled` | `true` | Serve Atom from Cassandra. |
| `substrate.cassandra.atom.prefix` | `substrate:atom:` | Key prefix for atoms. |
| `substrate.cassandra.atom.table-name` | `substrate_atoms` | The atom table. |
| `substrate.cassandra.atom.auto-create-schema` | `true` | Create the table at startup. |
| `substrate.cassandra.journal.enabled` | `true` | Serve Journal from Cassandra. |
| `substrate.cassandra.journal.prefix` | `substrate:journal:` | Key prefix for journals. |
| `substrate.cassandra.journal.table-name` | `substrate_journals` | The journal table. The clean-up table has `_cleanup` added. |
| `substrate.cassandra.journal.auto-create-schema` | `true` | Create both journal tables at startup. |

## Local development

```bash
docker run -p 9042:9042 cassandra:4.1
```

```yaml
spring:
  cassandra:
    contact-points: localhost:9042
    local-datacenter: datacenter1
    keyspace-name: app
```

Create the keyspace first, for example with `cqlsh`:
`CREATE KEYSPACE app WITH replication = {'class': 'SimpleStrategy', 'replication_factor': 1};`
