# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

While substrate is in 0.x, the API is considered beta and breaking changes may
occur between minor versions. The 1.0.0 release will mark API stability.

## [Unreleased]

### Breaking changes

- codec 0.12.0 (was 0.10.0), which replaces its own `TypeRef` with
  [Specular](https://jwcarman.org/specular/)'s. The `TypeRef` overloads of
  `AtomFactory`, `JournalFactory` and `MailboxFactory` now take
  `org.jwcarman.specular.TypeRef`. To upgrade:
  1. Move your own `codec-bom` import to 0.12.0 or later. Codec 0.10.0 and
     earlier no longer work with Substrate.
  2. Replace `import org.jwcarman.codec.TypeRef` with
     `import org.jwcarman.specular.TypeRef`, and any call to its `getType()`
     with `type()`. `substrate-api` brings `org.jwcarman:specular` with it.
  3. If you store a subclass of the type an atom, journal or mailbox was
     created for, check that Jackson has type information for it
     (`@JsonTypeInfo`). Without it, codec's Jackson modules now leave out the
     fields the subclass adds when writing. They were already lost on reading.

  Codec's auto-configurations also declare their beans as `CodecFactory` rather
  than as `JacksonCodecFactory` and so on, so inject `CodecFactory`.

- The callback methods that take a `Consumer<SubscriberConfig<T>>` have names of
  their own: `subscribeWith` on `Atom`, `Journal` and `Mailbox`, and
  `subscribeAfterWith` and `subscribeLastWith` on `Journal`. They were overloads
  of `subscribe`, `subscribeAfter` and `subscribeLast`, which also take a
  `Subscriber`, so a lambda matched both and did not compile unless its
  parameter had a type. Rename the calls that pass a customizer; a plain lambda
  now works for both:

  ```java
  // before
  atom.subscribe((Snapshot<Session> s) -> render(s.value()));
  atom.subscribe((SubscriberConfig<Snapshot<Session>> cfg) -> cfg.onNext(...));

  // after
  atom.subscribe(s -> render(s.value()));
  atom.subscribeWith(cfg -> cfg.onNext(...));
  ```

- `substrate-rabbitmq` no longer provides a Journal, only its notifier. RabbitMQ
  Streams can't keep what a Journal promises, and a slow answer from the broker
  could make a journal look finished. To upgrade:
  1. Add another backend module for journals, such as `substrate-redis` or
     `substrate-postgresql`. **Without one, journals are kept in memory on each
     node**, and only a warning in the log says so.
  2. Remove the `substrate.rabbitmq.journal.*` properties. The application
     doesn't start while one is set, unless
     `substrate.rabbitmq.journal.enabled` is `false`.
  3. Entries already in RabbitMQ Streams are not moved. The module no longer
     brings `com.rabbitmq:stream-client`.

- A subscription no longer ends with `Errored` at the first read that fails. Reads are tried again, and it ends once they have failed for 30
  seconds. With
  `substrate.subscription.error-after=0s`, the first failure ends it, as before.
- `subscribe` on an atom or a mailbox no longer throws when the notifier can't be
  subscribed to. The subscription ends with `Errored`, as a journal's does.
- `subscribeAfter` throws `IllegalArgumentException` at once for an ID that
  isn't in the backend's format. The subscription used to end with `Errored`,
  or with whatever the backend made of the ID.
- Reads of a journal on NATS and Hazelcast throw when they fail. They used to
  return nothing, so an outage looked like a quiet journal, and on NATS a slow
  answer could end a completed journal early.
- Values of atoms and mailboxes are decoded on the thread that calls `next`, or
  on the callback's own thread, and once for each subscription. A slow codec or
  payload transformer can therefore keep `next` past its timeout, and sees that
  thread's transaction and security context.
- On `substrate-postgresql`, journal operations no longer take part in the
  caller's transaction. Each has a connection and a transaction of its own.
  1. What is appended, created, completed or deleted stays when the transaction
     around it rolls back. If an entry should exist only after a commit, append it
     then, for example from a `@TransactionalEventListener`.
  2. A thread that uses a journal inside a transaction needs a second connection.
     **Make the pool larger than the number of threads that can do so at once**,
     and give it a timeout. Otherwise they can use up the pool and wait for each
     other: with HikariCP's defaults, ten such threads stop everything that needs a
     connection for 30 seconds, and then fail.
- A rolling deploy from 0.12 on PostgreSQL works, but journals are worse off while
  it lasts: notifications between old and new instances are lost for journals that
  a new instance created, and a subscriber on an old instance doesn't learn that
  one of those was deleted. Keep the deploy short.
- `substrate-redis` stores journals in a new way and keeps the whole journal
  contract. `create` throws `JournalAlreadyExistsException` for a name in use,
  journals expire when nothing is appended for their inactivity TTL, each entry
  has a TTL of its own, and `append` after `complete` throws
  `JournalCompletedException`. To upgrade:
  1. Let journals finish first. **Journals written by an earlier version can't be
     read**, and instances of both versions must not run side by side: they don't
     see each other's journals.
  2. Remove what is left of the old ones once no old instance runs. Some have no
     TTL and would stay for ever. The new keys begin with a brace, so this
     doesn't match them. If you set `substrate.redis.journal.prefix`, put it here:
     `redis-cli --scan --pattern 'substrate:journal:*' | while IFS= read -r key; do redis-cli unlink "$key"; done`
  3. Use Redis 6.2 or later, and one that doesn't evict keys (`maxmemory-policy noeviction`). A
     journal that loses one of its keys counts as expired.
  4. Remove `substrate.redis.journal.default-ttl`. It never had an effect through
     the Journal API. `RedisJournalSpi`'s constructor no longer takes it.
- `substrate-nats` stores journals in a new way and keeps the whole journal
  contract, as `substrate-redis` does. TTLs are now those that the application
  gives, not one age for all journals. To upgrade:
  1. Use NATS Server 2.11 or later. An application with journals doesn't start on
     an older one.
  2. Remove `substrate.nats.journal.max-age`. The application doesn't start while
     it is set.
  3. Let journals finish first. **Journals written by an earlier version can't be
     read**, and instances of both versions must not run side by side: they don't
     see each other's journals.
  4. If you set `substrate.nats.journal.stream-name`, choose another name. The
     application doesn't start with a stream of an earlier version.
  5. Remove the old stream and bucket once no old instance runs:
     `nats stream rm substrate-journal` and
     `nats kv del substrate-journal-completed`.
  6. In a cluster, give the new stream replicas:
     `nats stream edit substrate-journals --replicas 3`. It starts with one.

  `substrate.nats.journal.max-messages` now applies to each journal, not to all
  together, so NATS may need more space. `substrate.nats.journal.fetch-timeout` is
  2 seconds by default instead of 50 milliseconds. `NatsJournalSpi`'s constructor
  no longer takes a maximum age. Threads that append to the same journal now wait
  for each other, so together they are no faster than one.
- `substrate-hazelcast` stores journals in a new way and keeps the whole journal
  contract, as `substrate-redis` does. A journal is now one entry of a map instead
  of a ring buffer. To upgrade:
  1. If your application is a client of a separate Hazelcast cluster, **add the
     `substrate-hazelcast` and `substrate-core` jars to the cluster's members**.
     Mailboxes now need them there too. Members inside your application have them.
  2. Remove `substrate.hazelcast.journal.ringbuffer-ttl`: journals have the TTLs
     that the application gives. Replace
     `substrate.hazelcast.journal.ringbuffer-capacity` with
     `substrate.hazelcast.journal.max-entries`. The application doesn't start
     while one of the old properties is set.
  3. Let journals finish first. **Journals written by an earlier version can't be
     read**, and instances of both versions must not run side by side: they don't
     see each other's journals.
  4. In a cluster that keeps running, destroy the old ring buffers, whose names
     begin with `substrate:journal:`, and the map `substrate-journal-completed`.

  If you configured Hazelcast for the journals yourself, configure the map
  `substrate-journals` instead. The application doesn't start if that map evicts
  entries or isn't in the `OBJECT` format. `HazelcastJournalSpi`'s constructor
  takes the map's name and no `ObjectMapper`, and the module no longer brings
  Jackson.
- `substrate-mongodb` stores journals in a new way and keeps the whole journal
  contract, as `substrate-redis` does. It needs no replica set. To upgrade:
  1. Remove `substrate.mongodb.journal.ttl`: journals have the TTLs that the
     application gives. The application doesn't start while it is set.
  2. Let journals finish first. **Journals written by an earlier version can't be
     read**, and instances of both versions must not run side by side: they don't
     see each other's journals.
  3. Allow the application to create indexes on the new collections,
     `substrate_journals` and `substrate_journals_entries`. If you set
     `substrate.mongodb.journal.collection-name`, choose another name, so that the
     old entries aren't mixed with the new journals.
  4. Drop the old collection, `substrate_journal`, once no old instance runs.
  5. Keep `substrate.journal.sweep.enabled` on. MongoDB no longer removes ended
     journals by itself.

  Journals no longer take part in a MongoDB transaction of the caller. Entries
  have to be smaller than 14 MB. `MongoDbJournalSpi`'s constructor no longer takes
  a TTL.
- `substrate-dynamodb` stores journals in a new way and keeps the whole journal
  contract, as `substrate-redis` does. An append still costs one write. To upgrade:
  1. Remove `substrate.dynamodb.journal.ttl`. It never had an effect. The
     application doesn't start while it is set.
  2. Let journals finish first. **Journals written by an earlier version can't be
     read**, and instances of both versions must not run side by side: they don't
     see each other's journals.
  3. The new table is `substrate_journals`, with an index named `due`. Substrate
     creates it **with on-demand capacity**, which has no upper limit on the bill.
     If you create tables yourself, [the docs](docs/backends/dynamodb.md#tables) have
     the command. If you set `substrate.dynamodb.journal.table-name`, choose another
     name: the application doesn't start with a table of an earlier version.
  4. Allow the application `dynamodb:Query` on the index,
     `table/substrate_journals/index/due`, and the other actions on the new table.
  5. Delete the old table, `substrate_journal`, once no old instance runs.
  6. Keep `substrate.journal.sweep.enabled` on. It removes ended journals, which
     DynamoDB's TTL can't do alone.

  Appends to the same journal now wait for each other, so together they are no
  faster than one: some 120 to 250 a second. `DynamoDbJournalSpi` keeps its
  constructor.
- `substrate-cassandra` stores journals in a new way and keeps the whole journal
  contract. To upgrade:
  1. Remove `substrate.cassandra.journal.default-ttl`. It was never used. The
     application doesn't start while it is set.
  2. Let journals finish first. **Journals written by an earlier version can't be
     read**, and instances of both versions must not run side by side: they don't
     see each other's journals.
  3. There are two new tables, `substrate_journals` and
     `substrate_journals_cleanup`. If you create tables yourself,
     [the docs](docs/backends/cassandra.md#creating-the-journal-tables-yourself) have the
     statements. If you set `substrate.cassandra.journal.table-name`, choose another
     name: the application doesn't start with a table of an earlier version.
  4. Delete the old table, `substrate_journal`, once no old instance runs.
  5. Keep `substrate.journal.sweep.enabled` on if you append entries with
     `Duration.ZERO`. It removes them once their journal has ended.

  Each append is now a lightweight transaction, and appends to the same journal
  wait for each other: some 300 to 900 a second for one journal, where it used to
  be thousands. Journals use `QUORUM` whatever the session's default is.
  `CassandraJournalSpi`'s constructor takes whether to create the tables instead of
  a TTL, and `createSchema()` is gone.
- Atoms on Cassandra are read and written with `QUORUM`, or `LOCAL_QUORUM` if
  `spring.cassandra.request.serial-consistency` is `local-serial`. They used the
  session's own consistency, which is `LOCAL_ONE` unless you set it. Reads take a
  little longer and need a majority of the copies, as writes already did. With
  several data centers, that is a majority across all of them, unless you
  [choose one](docs/backends/cassandra.md#several-data-centers).
  `CassandraAtomSpi`'s constructor takes whether to create the table, and
  `createSchema()` is gone.
- A handle from `JournalFactory.connect` throws `JournalNotFoundException` until it
  finds the journal, not only the first time.
- A journal's handles and subscriptions belong to that journal, not to its name.
  When it has expired or been deleted and the name is used again, they throw
  `JournalExpiredException` or end; before, they went on with the new journal. Call
  `connect` again.
- A journal that was deleted or has expired throws `JournalExpiredException` when it
  is read, and its subscriptions end. On most backends it used to read as empty, so a
  subscriber could wait for ever.
- `JournalSpi`, for other journal backends: `create` returns a `JournalRef`, `find`
  replaces `exists`, all other operations take the `JournalRef` instead of the
  key, `delete` returns whether it removed the journal, and `idOrder()` is
  required. `DefaultJournal`'s constructors changed with it. The Javadoc of
  `JournalSpi` now lists what a backend has to keep.
- In `substrate-core`, `JournalContext` takes `JournalReaders`, `AtomContext` and
  `MailboxContext` take `StateReaders`, `SubstrateProperties` has a fourth
  component, and `FeederSupport` is gone. This only concerns code that uses them
  itself.

### Added

- `substrate.atom.subscription.poll-interval`,
  `substrate.journal.subscription.poll-interval` and
  `substrate.mailbox.subscription.poll-interval` set how long an idle
  subscription waits before it reads the backend again without a notification.
  The default is still one second. A longer interval means fewer idle reads;
  `Expired`, and changes whose notification was lost or never sent, can then
  take that long to arrive.
- `substrate.subscription.error-after` sets how long reads may keep failing
  before subscriptions end with `Errored`: 30 seconds by default.
- `JournalSpi.idOrder()`, with which journal backends tell the order of their
  entry IDs.
- Every module publishes a CycloneDX SBOM (`-cyclonedx.json`) to Maven Central
  beside its jar, signed like the jar.
- Every push to `main` publishes the current `-SNAPSHOT` version to Maven
  Central's snapshot repository,
  `https://central.sonatype.com/repository/maven-snapshots/`.
- Each release carries signed build provenance, a GitHub attestation of the
  commit and workflow that built every jar and SBOM. The GitHub Release has
  each module's jar, its GPG signature and the provenance bundle
  (`substrate-X.Y.Z.intoto.jsonl`) attached. Check a downloaded jar with
  `gh attestation verify <jar> --repo jwcarman/substrate`.

### Changed

- The subscriptions to a journal on one node share their reads. An idle journal
  is read once every poll interval, however many subscriptions it has; before,
  each subscription read it. A new entry is read once and handed to all of them.
  A subscriber may now receive an entry up to about five seconds after its TTL
  has run out.
- The subscriptions to an atom or a mailbox on one node share their reads too. A
  thousand idle subscribers to one atom cost one read every poll interval
  instead of a thousand, and one thread instead of one each.
- `substrate-postgresql` reads a journal 1,000 entries at a time for a subscriber
  that is behind, instead of all at once.
- `substrate-bom` inherits from `substrate-parent` and is flattened on the way
  out, as the BOMs of the other `org.jwcarman` libraries are. The published BOM
  still has no parent and manages only substrate's own modules.
- The `url` and `scm` of every published pom now point at the repository.
  Modules used to inherit them with the module name appended, which gave
  links that didn't exist.
- `substrate-api` no longer depends on `codec-core`, whose `TypeRef` was all it
  used. `substrate-core` still brings it.
- `substrate-rabbitmq` brings `spring-boot-starter-rabbitmq` instead of
  `spring-boot-starter-amqp`, which in Spring Boot 4.2 no longer includes the
  RabbitMQ client.
- `substrate-etcd` brings Guava 33.8.0-jre. jetcd asks for 33.5.0-jre, which is
  open to [GHSA-xxph-c9ww-hj94](https://github.com/advisories/GHSA-xxph-c9ww-hj94).
- `Sweeper` and `DefaultBlockingSubscription` in `substrate-core` are final.

### Fixed

- A subscriber could end with `Expired` when its atom, journal or mailbox was
  deleted, if it read the backend just before the deletion notice arrived. It
  now waits up to 250 milliseconds for the notice, so a real `Expired` comes that
  much later.
- `substrate-postgresql`: with a connection pool that has auto-commit turned off,
  what was written to atoms and mailboxes outside a transaction was lost, without
  an error, and their notifications were never sent. Such writes are now
  committed at once. Inside a transaction they still take part in it.
- `substrate-postgresql`: a subscriber could miss an entry when several nodes or
  threads appended to one journal at once. Entries now become visible in the order
  of their IDs.
- `substrate-postgresql`: a journal created while a sweep removed an expired one
  with its name could lose its first entries.
- `substrate-postgresql`: journal deadlines go by the database's clock alone, so
  a node whose clock is off no longer shortens or lengthens them. The
  `substrate_journal` table has a new column, `token`, which the next start adds.
- `substrate-postgresql`: `append` threw for an entry that was stored, when removing
  old entries afterwards failed. It now logs a warning.
- The in-memory journal could keep an entry in a journal that was completed,
  deleted or replaced at the same moment.
- `substrate-postgresql`: a sweep could delete more expired rows at once than
  its batch size, depending on the query plan PostgreSQL chose.
- `substrate-rabbitmq`: after its connection to RabbitMQ dropped, a node never
  received another notification until it restarted. It now declares its queue
  again when it reconnects. The queue is named after the exchange with a random
  suffix instead of by the broker, so a RabbitMQ user limited to `amq.gen-*`
  queue names needs permission for `substrate-notify.*`.
- Cancelling a callback subscription interrupted the callback that was running,
  and `onCancelled` was then never called. The callback now finishes
  uninterrupted and `onCancelled` follows. Code that relied on the interrupt to
  end a blocked callback needs a timeout of its own.
- When a value or a journal entry can't be decoded, the log no longer has the
  codec's message, which can quote part of the content. It names the key and the
  exception's class. The subscription still ends with the whole exception.
- Mailboxes on DynamoDB expire on time. They used to last until DynamoDB deleted
  the item, days later or never: a late `deliver` succeeded, and subscribers
  waited instead of ending with `Expired`. A mailbox can now last up to a second
  longer than asked for, because DynamoDB counts in whole seconds. Reads of a
  mailbox are now strongly consistent, which DynamoDB charges at twice the read
  capacity; one that has just been created could otherwise look expired.
- On Hazelcast, a mailbox whose value was delivered never expired, and stayed in
  memory until it was deleted. It now ends when it was going to before the
  delivery. Mailboxes delivered by an earlier version still have to be deleted,
  or the map `substrate-mailbox` cleared.
- Atoms and mailboxes on Hazelcast no longer expire early. They used to end up to
  a second before their time, so one with a TTL of less than a second could be
  gone at once. They can now last up to two seconds longer than asked for,
  because Hazelcast counts in whole seconds.
- Atoms on Cassandra could be read as they were before a change that had been
  confirmed, or as missing right after they were created, and `touch` could then
  return `false` for a live atom. With three nodes, about one read in a hundred
  that directly followed a write from another application node was wrong.
- An application with atoms on Cassandra didn't start when the atom table was
  missing, although `substrate.cassandra.atom.auto-create-schema` was on.
- Several instances of an application can start at the same time while the tables
  on Cassandra don't exist yet. An instance could fail because one of Cassandra's
  nodes didn't know the new table yet.
- Subscribing to an empty journal on DynamoDB or Cassandra ended the subscription
  with `Errored`. The read behind it asked the database for a negative number of
  entries, which both reject.
- A journal subscriber on Hazelcast that was more than 1,000 entries behind
  received nothing more, and no error. 1,000 is the most Hazelcast allows in one
  read; Substrate now reads in as many steps as it takes. The same goes for
  `subscribeLast` with more than 1,000 entries.
- A subscriber that was far behind on a completed journal lost entries on Redis
  and Hazelcast: it was given two batches (of 100 on Redis) and then `Completed`,
  whatever was left. It now gets every entry first. On a journal still being
  written, it also no longer waits up to a second between batches.
- `subscribeLast` on DynamoDB left out older entries when the ones asked for came
  to more than 1 MB.
- A journal on NATS with more than about 1,000 entries couldn't be read from its
  start.
- Interrupting the thread that waits in `next` left the subscription's feeder
  running, and `cancel()` didn't stop it any more. It now ends with the
  subscription.
- Memory leak: every atom, journal or mailbox key that was ever subscribed to
  stayed in memory after its last subscription ended, until the application
  restarted. An application that uses a new key per request, as most do with
  mailboxes, grew without bound.

### Requirements

- Spring Boot 4.2.1 (was 4.1.1), the version codec 0.12.0 is built on.

## [0.12.0] - 2026-11-27

### Breaking changes

- `substrate-postgresql`: the schema now comes from a Liquibase changelog that
  [migratory](https://jwcarman.github.io/migratory/) runs at startup, so later
  releases can change it and roll your database forward instead of asking you
  to drop tables. The `substrate.postgresql.<primitive>.auto-create-schema`
  properties are removed, and the `V1__create_*.sql` scripts are no longer in
  the jar. To upgrade:
  1. Add `spring-boot-starter-liquibase` to your application. Spring Boot's own
     Liquibase run then needs a changelog of your application's own: add one
     (an empty `databaseChangeLog: []` will do), or set
     `spring.liquibase.enabled=false`, which leaves migratory running.
  2. Remove any `substrate.postgresql.*.auto-create-schema` settings. Spring
     Boot ignores them now.
  3. Existing databases need nothing else. The first start finds the tables the
     old scripts created and records them as done, keeping your data.
  4. To manage the schema yourself instead, set `migratory.enabled=false`, and
     either include `classpath:org/jwcarman/substrate/postgresql/db/changelog.xml`
     in your own Liquibase changelog, or create the schema with your own tool
     (for example from SQL generated with `liquibase update-sql`), in which
     case Liquibase isn't needed at runtime.

  `PostgresProperties.AtomProperties`, `JournalProperties` and
  `MailboxProperties` lost their `autoCreateSchema` component, so code that
  constructs them directly must drop that argument.

  All three primitives' tables are created, even when one is turned off with
  `substrate.postgresql.<primitive>.enabled=false`.

  Coming from a release before 0.9.0, drop `substrate_journal_entries` and
  `substrate_journal_completed` before upgrading, as 0.9.0's notes required;
  otherwise startup fails with "relation ... already exists".

## [0.11.0] - 2026-11-27

### Breaking changes

- `substrate-postgresql`: the `substrate.postgresql.notifier.poll-timeout`
  property is removed, and `PostgresNotifierSpi`'s constructor no longer takes
  a `pollTimeoutMillis` argument. The timeout never affected notification
  latency — `getNotifications` returns as soon as a notification arrives — it
  only set how long the idle listener blocked, and so how long shutdown could
  take. The listener now always blocks for 100ms at a time. If you set the
  property, delete it; Spring Boot ignores it either way. If you construct the
  notifier yourself, drop the last argument:

  ```java
  // before
  new PostgresNotifierSpi(jdbcTemplate, dataSource, "substrate_notify", 30_000);
  // after
  new PostgresNotifierSpi(jdbcTemplate, dataSource, "substrate_notify");
  ```

### Fixed

- `substrate-postgresql`: stopping the notifier no longer returns a closed
  connection to the pool. `stop()` used to interrupt the listener thread, and
  interrupting a virtual thread blocked in a socket read closes the socket, so
  the next borrower from the pool (Spring Modulith's
  `DefaultEventPublicationRegistry.destroy()`, in the reported case) failed
  with SQLSTATE 08003, "This connection has been closed". `stop()` now lets the
  listener exit on its own, which takes at most 100ms, and interrupts it only
  if it does not.
- `substrate-postgresql`: the notifier no longer puts a dead connection back in
  the pool after the LISTEN connection is lost. Failures from
  `getNotifications` bypass the pool's connection proxy, so the pool never
  learned the connection was broken.
- `substrate-postgresql`: connections the notifier returns to the pool are no
  longer left subscribed to the notification channel. The listener runs
  `UNLISTEN *` before releasing its connection.

### Documentation

- A documentation site at https://jwcarman.github.io/substrate/: getting
  started, concepts, a page for each of Atom, Journal and Mailbox and for each
  backend, guides to encryption, testing, operating and native images, and
  configuration, exceptions and design-principles references. API docs are
  published per release.
- The README now points at the site. For AI coding assistants, the site serves
  `llms.txt` and `llms-full.txt`, and the repository ships a `context7.json`.

## [0.10.0] - 2026-09-22

### Breaking changes

- `substrate-bom` no longer inherits Spring Boot's managed versions. It had a
  `<parent>`, and importing a BOM pulls in that BOM's *effective*
  dependencyManagement — after inheritance — so it re-exported every version
  Spring Boot manages to every consumer: 1929 managed entries, of which 13 were
  substrate's own. That silently overrode consumers' own pins; one downstream
  reactor sat on Boot 4.0.5 and Spring Framework 7.0.6 despite pinning 4.1.1.
  The BOM is now parentless and manages only substrate's own modules. If you were
  relying on substrate-bom to supply a third-party version, you now need to manage
  it yourself — which is the point.
- codec 0.10.0 (was 0.1.0). The `spi` package segment is gone:
  `org.jwcarman.codec.spi.{Codec, CodecFactory, TypeRef}` are now
  `org.jwcarman.codec.{Codec, CodecFactory, TypeRef}`. Substrate's public API
  exposes these types — `AtomFactory`, `JournalFactory` and `MailboxFactory` all
  take a `TypeRef` — so consumers must update their own imports. The codec
  auto-configuration classes also moved to a new `codec-autoconfigure` artifact
  under `org.jwcarman.codec.autoconfigure`.

### Requirements

- Spring Boot 4.1.1 (was 4.0.5). Substrate's parent drives the versions consumers
  inherit, so this is a compatibility statement, not just a build detail. Two of the
  versions it carries are major bumps: Lettuce 6.8.2 to 7.5.2 and the RabbitMQ
  stream client 0.23.0 to 1.6.0. Neither touches an API substrate calls — every
  signature in use is unchanged — and the full backend integration suite passes
  against both. Also moves Spring Data to the 2026.0.1 train, the MongoDB driver to
  5.8.1, and Spring Framework to 7.0.9.

## [0.9.0] - 2026-09-18

### Breaking changes

- `substrate-postgresql`: the journal schema changed. `substrate_journal_completed`
  is gone, replaced by a `substrate_journal` table holding each journal's lease and
  completion state, and `substrate_journal_entries` gained an `expires_at` column.
  Existing journal tables are not migrated — drop them and let the auto-create
  script rebuild the schema.
- `substrate-postgresql`: `PostgresJournalSpi` now enforces the journal lifecycle
  the SPI contract describes. `append` on a journal that was never created, has
  outlived its lease, or has been completed now throws `JournalExpiredException` /
  `JournalCompletedException` instead of silently inserting a row; `create` on a
  live journal throws `JournalAlreadyExistsException`; `complete` on a dead journal
  throws `JournalExpiredException`. Code that appended without calling
  `JournalFactory.create(...)` first must now create the journal.

### Fixed

- `substrate-postgresql`: journal TTLs had no effect. `append(key, data, entryTtl)`
  and `complete(key, retentionTtl)` accepted their `Duration` and ignored it, the
  schema had nowhere to record a deadline, and `PostgresJournalSpi` inherited the
  no-op `sweep` from `AbstractJournalSpi` — so the journal `Sweeper` that
  `SubstrateAutoConfiguration` registers woke on its interval, deleted nothing and
  slept again, for the life of the process. Journal entries on PostgreSQL were
  bounded only by `max-len` (positionally, via an in-memory counter that reset on
  restart), never by time. Entry TTL, inactivity TTL and retention TTL are now all
  honoured: deadlines live in `substrate_journal.dies_at` and
  `substrate_journal_entries.expires_at`, every read is gated on them, and `sweep`
  reclaims both past-deadline journals and past-deadline entries with the same
  batched `FOR UPDATE SKIP LOCKED` delete `PostgresAtomSpi` already used.
- `substrate-postgresql`: `PostgresMailboxSpi` also inherited the no-op `sweep`, so
  expired mailbox rows accumulated forever. Reads were already gated on
  `expires_at`, so expired mailboxes behaved as gone — this was a storage leak
  rather than a correctness bug. It now sweeps.
- `substrate-core`: `DefaultAtom` drew its staleness tokens from
  `ThreadLocalRandom`. Tokens are what `compareAndSet` compares, so they are
  concurrency-control material; they now come from `SecureRandom`.
- `substrate-mongodb`: `MongoDbAtomSpi` converted `Instant` to `java.util.Date`
  purely to build the compare-and-set aggregation pipeline. The driver encodes
  `Instant` directly, so the conversion is gone.

### Documentation

- `substrate-core`'s SPI and contract types are now documented for javadoc:
  `JournalSpi`'s parameters, `Notifier`, `Notification`, `ConfiguredSubscriber`,
  `ExpiringEntry`, `PayloadTransformer`, `ShutdownCoordinator`, `JournalLimits`,
  the `Abstract*Spi` bases, `Sweeper`, and the `Default*` / `InMemory*`
  implementations. The Maven Central publish runs javadoc non-quiet, so these
  showed up as build annotations; 317 warnings across the reactor are down to 245,
  and 100 to 28 within `substrate-core`.

## [0.8.2] - 2026-09-17

### Fixed

- Cancelling a subscription no longer interrupts its feeder thread. The canceller
  returned by `FeederSupport.start` used to call `Thread.interrupt()`, which could
  land while the feeder was blocked in a backend call. Drivers that cannot survive
  an interrupt mid-socket-read — pgjdbc in particular — respond by closing the
  socket, so the read failed with `SQLSTATE(08006)` and the pooled connection was
  discarded as broken. An application that opens a subscription per client (one
  journal subscription per SSE connection, say) burned a pooled connection and
  logged a stack trace on every reconnect. The feeder is now stopped
  cooperatively: the canceller clears the running flag and releases the loop's
  semaphore, and an in-flight step runs to completion before the loop exits. No
  feeder step blocks indefinitely, so stop latency is unchanged in practice.
- `DefaultBlockingSubscription.cancel` now sets the handoff's `Cancelled` terminal
  before running the feeder canceller. With the interrupt gone, the terminal is
  what releases a feeder parked in `BoundedQueueHandoff.deliver` on a full queue.

## [0.8.1] - 2026-08-03

### Fixed

- `SubstrateAutoConfiguration` now declares that it runs after the codec
  auto-configurations (`afterName`, referenced by name because the codec modules
  are not compile dependencies, so an absent class makes the entry a no-op).
  Substrate's factory beans are `@ConditionalOnBean(CodecFactory.class)`, and
  `@ConditionalOnBean` only sees bean definitions registered so far. With no
  ordering declared, whether the codec auto-configuration had contributed its
  `CodecFactory` in time depended on the auto-configuration sorter's alphabetical
  fallback — that is, on class names. It happens to work for the codec modules
  shipped today, because `org.jwcarman.codec.*` sorts before
  `org.jwcarman.substrate.*`, but a codec whose class name sorted later produced
  an application with no `Notifier` and no `AtomFactory`, `JournalFactory` or
  `MailboxFactory` at all — silently, with no error, because the conditions
  simply did not match.

## [0.8.0] - 2026-08-03

### Breaking changes

- The `Snapshot` token is now a per-write random nonce rather than a hash of
  the value. As a result, `set()` with an unchanged value now moves the token
  and notifies subscribers, where previously it was silently invisible.
- `Atom<T>` gained an abstract `compareAndSet(Snapshot<T>, T, Duration)` method.
  `Atom` is a public API interface, so any consumer test double, decorator or
  delegating wrapper that implements it fails to compile until the method is
  added.
- `AtomSpi` gained an abstract `compareAndSet` method. Third-party `AtomSpi`
  implementations must implement it.
- Atom TTLs must now be strictly positive. `Duration.ZERO` and negative
  durations throw `IllegalArgumentException` from `AtomFactory.create`,
  `Atom.set`, `Atom.compareAndSet` and `Atom.touch`, where previously they were
  passed to the backend — which interpreted them inconsistently (Hazelcast read
  a zero TTL as *infinite*, producing an atom that never expired and was never
  swept; other backends read it as already expired or floored it at one
  second).
- Mailbox TTLs and Journal inactivity TTLs must now be strictly positive.
  `Duration.ZERO` and negative durations throw `IllegalArgumentException` from
  `MailboxFactory.create` and `JournalFactory.create`, matching the rule already
  applied to Atom TTLs. Previously these were validated against an upper bound
  only and passed straight to the backend, which interpreted them
  inconsistently — a zero mailbox TTL produced a mailbox that never expires on
  Hazelcast and DynamoDB, one that is already expired on the in-memory,
  PostgreSQL and MongoDB backends, and a Redis `EXPIRE`/`SET EX 0` error.
  Journal *entry* TTLs (`Journal.append`) and *retention* TTLs
  (`Journal.complete`) still accept `Duration.ZERO`: those are per-record
  retention hints, not leases, and zero has an established meaning there —
  "store without a TTL" — which the Cassandra, Redis, MongoDB and DynamoDB
  journal SPIs implement explicitly for both parameters. Hazelcast implements
  it for the retention TTL only; its `append` manages retention at the
  ringbuffer level and ignores the per-entry TTL entirely. On Redis,
  `complete(Duration.ZERO)` leaves the existing `EXPIRE` from the last `append`
  in place rather than retaining forever.
- `substrate-redis` changed its Atom storage format from a single packed
  Base64 string to a hash with separate `token` and `value` fields. Atoms are
  ephemeral leased state, so no migration path is provided — existing atoms
  should be allowed to expire, or the keys flushed. Atoms left in a running
  Redis in the old format now cause reads to fail with a `WRONGTYPE` error
  rather than being silently ignored, because `HGETALL` against a leftover
  string key errors. Flush the old keys, or let them expire, before
  upgrading.
- `substrate-hazelcast` now runs `EntryProcessor`s on cluster members, so this
  module's classes must be on every member's classpath. This is automatic for
  embedded Hazelcast; client-server deployments need the substrate jar on the
  members or user-code deployment enabled.

### Added

- `Atom.compareAndSet(Snapshot<T>, T, Duration)` — a conditional write that
  commits only when the atom's token still matches the given snapshot. Returns
  `false` when another writer won the race and throws `AtomExpiredException`
  when the atom is gone, so retry loops cannot spin against a dead atom.
- `AtomSpi.compareAndSet(...)` and `CasResult` for backend implementors.

### Changed

- `substrate-postgresql`: default `substrate.postgresql.notifier.poll-timeout`
  raised from `500ms` to `30s`. This timeout governs how long a single
  `getNotifications` call blocks when no notifications are arriving; it is
  not a polling interval. Notification latency is unaffected — incoming
  socket data wakes the blocking read immediately regardless of the timeout.
  Shutdown responsiveness is also unaffected — `stop()` closes the LISTEN
  connection and interrupts the listener thread. Raising the default reduces
  idle wakeup cycles when the channel is quiet. Under sustained NOTIFY
  load, the wakeup rate is governed by notification volume rather than this
  timeout. Deployments that want the old cadence can set the property
  explicitly.

### Fixed

- `Journal.append(T, Duration)` and `Journal.complete(Duration)` now reject a
  negative TTL with `IllegalArgumentException`. These parameters were validated
  against an upper bound only, so a negative duration reached the backend, where
  it is destructive rather than merely meaningless: Redis implements a
  non-positive `EXPIRE` as *delete the key*, so
  `append(data, Duration.ofSeconds(-1))` wiped out the entire stream — every
  previously appended entry included — after which `exists()` returned false and
  subsequent operations threw `JournalNotFoundException`. Cassandra rejected the
  same input with an `InvalidQueryException` (`USING TTL -1`) and MongoDB swept
  the document immediately. `Duration.ZERO` remains legal on both methods and
  still means "store without a TTL".
- `InMemoryJournalSpi` treated a zero entry TTL and a zero retention TTL as
  *already expired* rather than *no expiry*, contradicting the documented
  contract that the Cassandra, Redis, MongoDB and DynamoDB backends implement.
  `append(data, Duration.ZERO)` returned an entry ID and woke subscribers, but
  no `readAfter`/`readLast` ever returned the entry, and
  `complete(Duration.ZERO)` produced a completion that expired the instant the
  clock moved. Because `InMemoryJournalSpi` is the `@ConditionalOnMissingBean`
  fallback, this was the out-of-the-box behavior with no backend module on the
  classpath. Zero now means "no expiry" in memory, matching the other backends.
- `substrate-postgresql`: `PostgresNotifierSpi.isListening()` only became true
  after the first `getNotifications` call returned, so on a quiet channel it
  reported `false` for up to a full poll timeout after `start()`. It now flips
  as soon as the `LISTEN` statement succeeds, which is when the listener is
  genuinely subscribed.
- `substrate-hazelcast`: `set()` left the atom with no expiration between its
  `IMap.replace` and `setTtl` calls, because `replace` discards the entry's
  per-entry TTL. An interruption in that window produced an atom that never
  expired and was never swept. Both `set` and `compareAndSet` now apply value
  and TTL in one `EntryProcessor`.
- `substrate-redis`: `touch(...)` passed a raw `ttl.toSeconds()` to Redis
  `EXPIRE`. For any TTL under one second that evaluates to `0`, and Redis
  `EXPIRE key 0` deletes the key immediately and replies `1` — so `touch`
  destroyed the atom while returning `true`, directly contradicting
  `Atom.touch`'s documented contract ("true if the lease was successfully
  extended, false if the atom is already dead"). It is reachable from the
  public API because TTL is validated only against an upper bound. All Redis
  TTL paths now share a one-second floor.
- `substrate-dynamodb`: every write computed its expiry as
  `Instant.now().plus(ttl).getEpochSecond()` with no floor. DynamoDB expiry is
  second-granular, so `touch(Duration.ofMillis(500))` stamped the expiry on the
  current epoch second and returned `true`, after which the next `read()`
  reported the atom expired and `get()` threw `AtomExpiredException`. All four
  write paths now share a one-second floor, as Redis, Cassandra and etcd
  already did. The same helper also rounds the current instant *up* to the next
  whole second before adding the TTL, so a whole-second TTL now buys a full
  second of life instead of losing the fraction of the current second that had
  already elapsed. That shifts every DynamoDB atom expiry up to one second
  later than the equivalent 0.7.0 build produced — a visible change for
  whole-second TTLs, not only sub-second ones. Sub-second remainders are still
  truncated by `ttl.toSeconds()`, so a 1.9s TTL issued late in a second can
  still yield closer to 1.0s of life; that is no worse than before and matches
  what Redis and Cassandra already do.
- `substrate-dynamodb`: `read`, `exists` and the `compareAndSet` failure
  classifier all threw `NullPointerException` on an item carrying no `ttl`
  attribute, as a hand-written or legacy row would. All three now share one
  liveness check: a row with no `ttl` carries no proof of life and is treated
  exactly like an expired one, so `read` returns empty, `exists` returns
  `false`, and `compareAndSet` reports `ABSENT`.

## [0.7.0] - 2026-04-16

### Added

- GraalVM native-image support: `substrate-core` now ships
  `META-INF/spring/aot.factories` registering `SubstrateRuntimeHints`, which
  declares Jackson binding hints for the internal `RawNotification` wire
  envelope (and its nested `PrimitiveType` / `EventType` enums). Consumer
  payload types remain the consumer's responsibility.
- `substrate-crypto` now logs an INFO message at startup when AES-GCM
  encryption-at-rest is activated via the `substrate.crypto.shared-key`
  property, so operators can confirm at boot which key length and `kid` are
  in effect (e.g., `Substrate encryption-at-rest enabled: AES-256-GCM with
  shared key (kid=0)`).

### Changed

- Internal refactor: `DefaultJournal`, `DefaultAtom`, and `DefaultMailbox`
  constructors now accept a single `JournalContext` / `AtomContext` /
  `MailboxContext` record bundling the shared infrastructure dependencies
  (SPI, transformer, notifier, limits, shutdown coordinator), dropping
  constructor parameter counts to four. Consumers using the public factory
  API (`JournalFactory`, `AtomFactory`, `MailboxFactory`) are unaffected;
  only direct instantiators of the impl classes will see source-level
  changes.
- Internal cleanup: extracted shared NATS KV bucket provisioning and key
  sanitization from `NatsAtomSpi` and `NatsMailboxSpi` into a
  `NatsKvSupport` helper, eliminating ~17 lines of duplication on each
  file. No behavior change.

## [0.6.0] - 2026-04-15

### Breaking changes

- `JournalFactory.connect`, `AtomFactory.connect`, and `MailboxFactory.connect`
  now fail loudly when the named resource does not exist. The first operation on
  a handle returned from `connect(...)` throws `JournalNotFoundException`,
  `AtomNotFoundException`, or `MailboxNotFoundException` if no resource exists
  at that name, instead of silently returning empty reads or parked
  subscriptions.
  - Source compatibility is preserved — no method signatures changed. Consumers
    who previously relied on the silent-empty behavior will see the new
    exception thrown from the first operation on a connect-sourced handle.
  - `delete()` on a connect-sourced handle preserves its idempotent-no-op
    semantics — no existence probe is performed, so retry-safe cleanup code
    continues to work unchanged.
  - Migration: get-or-create patterns remain expressible as
    `try { create(...) } catch (*AlreadyExistsException) { connect(...) }`. The
    TTL-conflict policy is now the consumer's choice (previously silently
    dropped inside substrate).
- New abstract method `boolean exists(String key)` on `JournalSpi`, `AtomSpi`,
  and `MailboxSpi`. Backend implementers must add this method.

### Added

- `JournalNotFoundException`, `AtomNotFoundException`,
  `MailboxNotFoundException` in `substrate-api`.
- `exists(String key)` method on `JournalSpi`, `AtomSpi`, `MailboxSpi` for
  backend implementers.

### Fixed

- Feeder threads no longer log a WARN with a stack trace when a subscription
  is cancelled mid-SPI-call. Driver-specific wrapper exceptions carrying an
  `InterruptedException` cause (e.g., Lettuce's `RedisCommandInterruptedException`)
  are now recognized as normal cancellation and exit the feeder cleanly without
  firing `handoff.error`.

## [0.5.0] - 2026-04-15

### Changed

- **Handoff rendezvous internals simplified** — the five-class hierarchy
  in `substrate-core` (`NextHandoff` + `AbstractHandoff` +
  `AbstractSingleSlotHandoff` + `CoalescingHandoff` + `SingleShotHandoff`
  + `BlockingBoundedHandoff`) collapses to one interface (`Handoff`) and
  two implementations (`SingleSlotHandoff` for Atom/Mailbox,
  `BoundedQueueHandoff` for Journal). Values and terminal markers now
  live in separate fields, so terminals are sticky, pending values
  always drain first, and `markCancelled` stops being a special case.
  Per-primitive delivery semantics (mailbox's exactly-once auto-complete,
  atom's deliver-on-change, journal's deliver-every-entry) move into the
  primitive feeders. Internal-only refactor — no API change for code
  that consumes `BlockingSubscription`/`Subscription`. Removes the
  "Cancelled marker dropped: queue full" edge case.

### Added

- **`substrate-etcd` module** — `AtomSpi` backed by etcd (Atom only;
  etcd doesn't map cleanly to Journal or Mailbox semantics). Uses
  etcd's native primitives so the backend avoids the CAS/touch hacks
  other backends need: `create`/`set` run as atomic `txn` compares,
  TTL is enforced via leases, and `touch` rotates keys onto fresh
  leases with a `modRevision` CAS that prevents the read-then-rewrite
  value regression that burned us on Cassandra. Recommended for
  small-state atoms (session/config/flag-sized, well under etcd's
  ~64KB practical value ceiling).

### Fixed

- **Sonar cleanups.** Redis auto-configurations (`RedisAtom`,
  `RedisJournal`, `RedisMailbox`, `RedisNotifier`) now fail fast with
  `Objects.requireNonNull` if `LettuceConnectionFactory.getNativeClient()`
  returns null, instead of throwing an opaque NPE. Etcd error-path tests
  extract locals out of `assertThatThrownBy` lambdas so only one
  throwing invocation remains per lambda.

- **Test robustness.** `BoundedQueueHandoffTest` uses Awaitility to wait
  for producer/consumer threads to actually enter `WAITING` state before
  signaling, replacing fixed `Thread.sleep` calls. Tests are now
  deterministic under load instead of timing-dependent.

## [0.4.0] - 2026-04-13

### Added

- **`PayloadTransformer` SPI** in `substrate-core` — a hook that sits between
  the `Codec` and the backend `*Spi` on every primitive's read/write path.
  Identity pass-through is the default (zero behavior change for existing
  users); users who register a `@Bean PayloadTransformer` can rewrite the
  raw byte stream on its way to and from storage. Primary intended use is
  encryption-at-rest; secondary uses include compression, integrity signing,
  and custom framing. Staleness tokens are still computed from plaintext, so
  non-deterministic transformers (e.g. AES-GCM with a random nonce) do not
  break change detection.
- **`substrate-crypto` module** — optional AES-GCM encryption-at-rest built
  on the `PayloadTransformer` SPI. Set `substrate.crypto.shared-key` to a
  base64 AES key for zero-code encryption, or register a custom
  `SecretKeyResolver` bean for key rotation backed by KMS / Vault / keystore.
  Wire format is `[kid(4) | nonce(12) | ciphertext+tag]`, so rotation is
  supported from day one — old ciphertext stays readable as long as the
  resolver can serve historical kids. AES-GCM is the only algorithm shipped
  by this module; anyone needing ChaCha20-Poly1305, AES-GCM-SIV, or anything
  else can write their own `PayloadTransformer` implementation and register
  it directly.
- **`substrate.nats.journal.fetch-timeout`** (default `50ms`) and
  **`substrate.nats.journal.tail-batch-size`** (default `100`) — new NATS
  journal properties that govern real-time tail latency. The previous
  hard-coded 500ms fetch timeout made every SSE-style delivery stall half
  a second; the new defaults push per-event latency into the single-digit
  millisecond range.
- **`SilencePullStatusWarnings`** `ErrorListener` in `substrate-nats` —
  drop-in replacement for nats.java's default `ErrorListenerLoggerImpl` that
  suppresses the noisy 404 "No Messages" `pullStatusWarning` that fires at
  the end of every `pullNoWait` request. Wire it into `Options.Builder
  .errorListener(...)` when constructing the `Connection`.

### Changed

- **Atom staleness token truncated to 128 bits.** `Snapshot<T>.token()` now
  returns a 22-character Base64URL string (first 128 bits of SHA-256) instead
  of the full 43-character 256-bit digest. Truncation preserves cryptographic
  distribution across the retained bits; 128-bit pairwise collision odds are
  ~1 in 3.4 × 10³⁸, which is essentially never for atom change-detection and
  CAS semantics. The `token()` return value is opaque to callers, so code that
  compared tokens for equality (the only supported operation) keeps working
  without changes.
- **NATS journal reads switched to `pullNoWait`.** Journal reads are now
  snapshot operations — "give me everything in the stream right now" — rather
  than blocking until either a batch fills or a timeout elapses. Combined
  with the configurable batch and timeout, real-time tailing no longer stalls
  ~500ms per delivery.
- **`InMemoryJournalSpi` allows subscribe-before-publish.** `readAfter` and
  `readLast` on a never-created key now return an empty list instead of
  throwing `JournalExpiredException`, matching the NATS backend's semantics.
  Observers can attach to a journal before the producer has written
  anything — the common MCP session-stream pattern. When an in-memory
  journal actually dies (inactivity TTL elapsed, retention expired, or
  explicit `delete`), it leaves a 5-minute tombstone so subscribers still
  see `JournalExpiredException` for a grace window before it fades to
  "never existed."

### Fixed

- **`NatsAtomSpi.set()` / `touch()` no longer fight over NATS KV revisions.**
  The previous implementation used `kv.update(key, value, revision)` for
  CAS-on-revision. Any concurrent `touch()` bumped the revision between a
  `set()`'s read and its update, causing the `set()` to fail the CAS and
  bubble up as a spurious `AtomExpiredException`. Atom's `set()` is
  semantically an unconditional overwrite-if-alive — not a compare-and-swap —
  so we now use `kv.put()` and keep only the existence check. Concurrent
  writers still get last-write-wins, which is the contract.
- **`CassandraAtomSpi.touch()` no longer clobbers newer values.** The old
  implementation did `SELECT` then `UPDATE ... IF EXISTS` with the read
  value. `IF EXISTS` only checks row existence, not content — so if a
  concurrent `set()` landed between the two statements, `touch()` would
  write the older value back on top of the newer one. Switched to
  `UPDATE ... IF token = ?` with an LWT on the token we just read, so
  concurrent writers produce a clean CAS failure instead of a data
  regression.

## [0.3.0] - 2026-04-11

### Breaking changes

#### Subscriber-based callback API

The callback subscribe API has been rewritten around `Subscriber<T>` and
`SubscriberConfig<T>`, replacing the previous `Consumer<T> onNext` +
`Consumer<CallbackSubscriberBuilder<T>> customizer` pattern.

**Removed types:**
- `CallbackSubscription` (marker interface) — callback subscribe methods
  now return plain `Subscription`
- `CallbackSubscriberBuilder<T>` — replaced by `SubscriberConfig<T>`

**Removed internal types:**
- `DefaultCallbackSubscriberBuilder<T>`
- `LifecycleCallbacks<T>`

**Changed subscribe signatures on Atom, Journal, and Mailbox:**

```java
// Before
CallbackSubscription subscribe(Consumer<T> onNext);
CallbackSubscription subscribe(Consumer<T> onNext, Consumer<CallbackSubscriberBuilder<T>> customizer);

// After
Subscription subscribe(Subscriber<T> subscriber);
Subscription subscribe(Consumer<SubscriberConfig<T>> customizer);
```

Migrate by either passing a `Subscriber<T>` lambda directly or using
the `SubscriberConfig<T>` customizer:

```java
// Lambda (simplest case — Subscriber is a @FunctionalInterface)
atom.subscribe((Snapshot<Session> snap) -> process(snap));

// SubscriberConfig customizer (for lifecycle handlers)
atom.subscribe(cfg -> cfg
    .onNext(snap -> process(snap))
    .onExpired(() -> reconnect())
    .onError(err -> log.error("boom", err)));
```

#### `NotifierSpi` is now byte-oriented (internal SPI)

The notifier backend SPI collapsed from `(String key, String payload)` to
opaque `byte[]` broadcast. This is an internal SPI change that only affects
custom `NotifierSpi` implementations — the public `Atom`/`Journal`/`Mailbox`
subscribe API is unchanged.

```java
// Before
public interface NotifierSpi {
  void notify(String key, String payload);
  NotifierSubscription subscribe(NotificationHandler handler);
}

// After
public interface NotifierSpi {
  void notify(byte[] payload);
  NotifierSubscription subscribe(Consumer<byte[]> handler);
}
```

Backends become dumb opaque-bytes transports: one channel/topic/subject
per node, no magic string sentinels, no type awareness. All the routing
and type discrimination moved up into the new `DefaultNotifier` layer in
`substrate-core`.

Two backend-config renames came with this: `substrate.redis.channelPrefix`
→ `substrate.redis.channel`, and `substrate.nats.subjectPrefix` →
`substrate.nats.subject`. Both now hold a single channel/subject name
instead of a prefix for fan-out.

### Added

#### Graceful shutdown coordinator

New `ShutdownCoordinator` bean registered as a Spring `SmartLifecycle` at
phase `Integer.MAX_VALUE`. It runs **before** the web server's graceful
shutdown phase and cancels every active substrate subscription, releasing
the feeder threads that back them. This fixes a 30-second hang at
`ApplicationContext` close when an SSE-style application holds long-lived
substrate subscriptions — Tomcat's graceful shutdown was waiting for
in-flight async requests whose `SseEmitter`s were parked inside
`BlockingSubscription.next(...)`.

Subscriptions auto-register on construction and unregister on cancel or
terminal state. Late registration after `stop()` cancels immediately.
Fan-out cancellation runs one virtual thread per subscription joined with
a bounded 5-second deadline.

#### New `NextResult.Cancelled<T>` variant

A new sealed variant on `NextResult<T>` distinct from `Completed` /
`Expired` / `Deleted`. Fires when the **local subscription** was torn
down via `cancel()` or the shutdown coordinator — the underlying
primitive is unaffected and other subscribers on other nodes keep
working. Clients that observe `Cancelled` should typically treat it as
"reconnect and resume" rather than "the data source is done."

This is a **breaking change** for exhaustive switch expressions over
`NextResult<T>` — add a `case NextResult.Cancelled<T> ignored -> ...`
branch.

#### Typed notifier routing layer (`DefaultNotifier`)

A new typed `Notifier` interface and `DefaultNotifier` implementation in
`substrate-core` replace direct `NotifierSpi` usage everywhere inside
core. Notifications are now delivered as a sealed `Notification`
hierarchy (`Changed` / `Completed` / `Deleted`), and `DefaultNotifier`
owns a per-`(PrimitiveType, key)` routing map that only delivers events
to the handlers that asked for them. No more client-side key filtering
in `FeederSupport`, no more magic `"__DELETED__"` / `"__COMPLETED__"`
sentinel strings on the wire.

The `Notifier` interface has seven typed producer methods and three
typed consumer methods:

```java
void notifyAtomChanged(String key);
void notifyAtomDeleted(String key);
void notifyJournalChanged(String key);
void notifyJournalCompleted(String key);
void notifyJournalDeleted(String key);
void notifyMailboxChanged(String key);
void notifyMailboxDeleted(String key);

NotifierSubscription subscribeToAtom(String key, Consumer<Notification> handler);
NotifierSubscription subscribeToJournal(String key, Consumer<Notification> handler);
NotifierSubscription subscribeToMailbox(String key, Consumer<Notification> handler);
```

`PrimitiveType` and `EventType` enums are package-private to the notifier
package — they're serialization implementation details that never appear
in public signatures.

### Changed

- **`DefaultCallbackSubscription` removed, replaced by
  `CallbackPumpSubscription`.** The push-style subscriber is now a thin
  wrapper around a `BlockingSubscription`: a dedicated virtual thread
  pumps values from the blocking source and dispatches each `NextResult`
  to the appropriate `Subscriber<T>` method. The pump loop is a
  `static` method that takes `(source, subscriber)` as locals, which
  means the `Thread.ofVirtual().start(...)` lambda captures locals
  instead of `this` — no `this`-escape from the constructor.
- **`DefaultJournal` / `DefaultJournalFactory` now take a `JournalLimits`
  record** bundling `(subscriptionQueueCapacity, maxInactivityTtl,
  maxEntryTtl, maxRetentionTtl)`. Dropped both constructors from 8
  parameters to 5.
- **`FeederSupport.start(...)` takes a `BiFunction<String,
  Consumer<Notification>, NotifierSubscription>` subscribe binding**
  instead of a `NotifierSpi` + type. Each primitive passes its own
  `notifier::subscribeToAtom` / `subscribeToJournal` / `subscribeToMailbox`
  method reference. The feeder never needs to mention `PrimitiveType`.

### Fixed

- **Spring context shutdown no longer hangs** when the application holds
  active substrate subscriptions (see ShutdownCoordinator above).
- **`NotifierSpi.markCancelled()` idempotency** fix in
  `BlockingBoundedHandoff` — the second call no longer tries to add a
  second `Cancelled` marker to the handoff queue.
- **`BlockingSubscription` default `close()`** now has test coverage
  demonstrating the `try-with-resources` → `cancel()` delegation in
  `substrate-api`.

### Internal

- Removed seven test-only "convenience constructors" from `DefaultAtom`,
  `DefaultJournal`, `DefaultMailbox`, their factories, and
  `DefaultBlockingSubscription`. They existed only to let tests skip
  passing a `ShutdownCoordinator`. Tests now declare a `private final
  ShutdownCoordinator coordinator = new ShutdownCoordinator()` field
  and pass it explicitly.
- Full Sonar pass: 1 bug and 29 code smells cleared, three new-code
  coverage gaps closed. Quality gate back to green.
- Dead `substrate.journal.max-ttl=7d` key removed from
  `substrate-defaults.properties` (the schema split into
  `max-inactivity-ttl` / `max-entry-ttl` / `max-retention-ttl` long ago;
  the defaults file never caught up).

## [0.2.1] - 2026-04-11

### Added

- **`BlockingSubscription` now extends `AutoCloseable`** with a default
  `close()` that delegates to `cancel()`. This makes try-with-resources
  the natural cancellation pattern for blocking subscriptions:

  ```java
  try (BlockingSubscription<Snapshot<Session>> sub = atom.subscribe()) {
      while (sub.isActive()) {
          // ... pull values via sub.next(timeout)
      }
  }
  ```

  No source-level breakage for existing callers — `cancel()` still works
  the same way, and the new `close()` is a default method.

### Documentation

- Substantial README rewrite to fix incorrect API examples that slipped
  into 0.2.0. The Atom, Journal, and Mailbox sections now use verified
  signatures: `Journal.append(data, ttl)`, `Journal.complete(retentionTtl)`,
  `Journal.subscribeAfter(id)` instead of a non-existent
  `subscribe(lastSeen)`, `JournalEntry.data()` instead of `.value()`,
  `JournalFactory.create(name, type, inactivityTtl)`, and the actual
  callback subscribe overloads with the `CallbackSubscriberBuilder`
  customizer for lifecycle handlers.

## [0.2.0] - 2026-04-11

### Breaking changes

#### Backend module consolidation

The 20 per-primitive backend modules from 0.1.0 have been consolidated into 9
per-backend modules. Each backend now ships a single module containing all SPI
implementations that backend supports. Update your dependencies as follows:

| Removed artifact | Replaced by |
|---|---|
| `substrate-journal-redis` | `substrate-redis` |
| `substrate-mailbox-redis` | `substrate-redis` |
| `substrate-notifier-redis` | `substrate-redis` |
| `substrate-journal-postgresql` | `substrate-postgresql` |
| `substrate-mailbox-postgresql` | `substrate-postgresql` |
| `substrate-notifier-postgresql` | `substrate-postgresql` |
| `substrate-journal-hazelcast` | `substrate-hazelcast` |
| `substrate-mailbox-hazelcast` | `substrate-hazelcast` |
| `substrate-notifier-hazelcast` | `substrate-hazelcast` |
| `substrate-journal-nats` | `substrate-nats` |
| `substrate-mailbox-nats` | `substrate-nats` |
| `substrate-notifier-nats` | `substrate-nats` |
| `substrate-journal-mongodb` | `substrate-mongodb` |
| `substrate-mailbox-mongodb` | `substrate-mongodb` |
| `substrate-journal-dynamodb` | `substrate-dynamodb` |
| `substrate-mailbox-dynamodb` | `substrate-dynamodb` |
| `substrate-journal-cassandra` | `substrate-cassandra` |
| `substrate-journal-rabbitmq` | `substrate-rabbitmq` |
| `substrate-notifier-rabbitmq` | `substrate-rabbitmq` |
| `substrate-notifier-sns` | `substrate-sns` |

#### Package moves

Backend classes moved from `org.jwcarman.substrate.{primitive}.{backend}` to
`org.jwcarman.substrate.{backend}.{primitive}`. For example,
`org.jwcarman.substrate.journal.redis.RedisJournalSpi` is now
`org.jwcarman.substrate.redis.journal.RedisJournalSpi`.

#### Configuration property path changes

Properties moved from `substrate.{primitive}.{backend}.*` to
`substrate.{backend}.{primitive}.*`. For example:

| Old (0.1.0) | New (0.2.0) |
|---|---|
| `substrate.journal.redis.prefix` | `substrate.redis.journal.prefix` |
| `substrate.mailbox.redis.default-ttl` | `substrate.redis.mailbox.default-ttl` |

#### Per-primitive enable/disable

Each primitive can now be disabled individually via
`substrate.{backend}.{primitive}.enabled=false` (all enabled by default).

### Notifier reframed as an internal SPI

`NotifierSpi` is no longer a user-facing primitive. It exists as a pluggable
cross-node wake-up transport that the three primitives (Atom, Journal,
Mailbox) use internally to notify subscribers when state changes. Each
backend module supplies its own `NotifierSpi` implementation
automatically; you don't need to interact with it directly.

### Added

#### Atom — distributed AtomicReference

A new primitive for distributed leased values:

- **`AtomSpi`** with `create`, `read`, `set`, `touch`, `delete`, and lazy
  expiry on read.
- **`Atom<T>`** typed wrapper with subscription support for change
  notifications.
- **`AtomFactory`** with both eager `create(...)` and lazy `connect(...)`
  modes.
- TTL-based leasing with SHA-256 staleness tokens to detect concurrent
  modifications.
- **Atom backend support** for all 7 storage backends:
  Cassandra, DynamoDB, Hazelcast, MongoDB, NATS, PostgreSQL, Redis.

#### Journal lifecycle state machine

Journals now have an explicit lifecycle: **active → completed → expired**.

- **`Journal.complete()`** marks a stream as immutable; further `append`
  calls throw `JournalCompletedException`.
- **`JournalCompletedException`** signals an attempt to write to a completed
  journal.
- **Inactivity TTL + retention TTL**: a completed journal stays readable until
  its retention TTL expires.
- **`isComplete(key)`** SPI method for backends and consumers to detect the
  terminal state.

#### Mailbox single-shot semantics

- **`MailboxFullException`** is thrown if a second `deliver` is attempted on
  the same mailbox; the first delivery is preserved.
- **`MailboxExpiredException`** is thrown if a read or deliver targets an
  expired mailbox.
- Mailboxes are explicitly created via `MailboxFactory.create(name, ttl)`
  before delivery, separating creation from delivery semantics.

#### Unified subscription model

All three primitives (Atom, Journal, Mailbox) share the same subscription
abstractions:

- **`BlockingSubscription<T>`** — `next(Duration)` returns a `NextResult<T>`
  sealed interface (`Value`, `Timeout`, `Completed`, `Expired`, `Deleted`,
  `Errored`) that exhaustively models all subscription outcomes.
- **`CallbackSubscription`** — fluent `CallbackSubscriberBuilder` for
  `onError`, `onExpiration`, `onDelete`, `onComplete` handlers.
- **Three internal handoff strategies** matched to each primitive's needs:
  coalescing latest-wins (Atom), bounded blocking FIFO (Journal), and
  single-shot sealed (Mailbox).

#### Sweeper

- **`Sweeper`** — single per-primitive background virtual thread that calls
  `Sweepable.sweep(int)` on a jittered schedule to evict expired entries.
  Replaces the previous per-SPI cleanup approaches.
- **`Sweepable`** — opt-in interface for SPIs that need active expiry.

#### Operability

- Feeder thread lifecycle logging at `DEBUG` (start/exit) and `WARN`
  (unexpected errors), routed through `org.apache.commons.logging`.
- Comprehensive Javadoc on all public API types in `substrate-api`.
- Per-primitive Spring Boot conditional beans
  (`substrate.<backend>.<primitive>.enabled`).

### Changed

- `RawAtom`, `RawJournalEntry`, and other records with `byte[]` fields now
  override `equals`/`hashCode`/`toString` to use content-based semantics for
  the array components, fixing reference-equality surprises.
- In-memory SPIs share an internal `ExpiringEntry<V>` helper for TTL
  bookkeeping.
- `NextHandoff` implementations share an `AbstractHandoff` /
  `AbstractSingleSlotHandoff` hierarchy that captures the common terminal-mark
  dispatch and pull-loop scaffolding.

### Fixed

- The in-memory fallback warning messages now reference real backend module
  names (`substrate-redis`) instead of the per-primitive names from 0.1.0
  that no longer exist.
- `DefaultCallbackSubscription.cancel()` now actually runs the canceller
  closure, eliminating a feeder-thread + notifier-subscription leak on
  cancellation.
- `BlockingSubscription` no longer spins after thread interrupt — `done` is
  flipped on the interrupt path so `isActive()` returns false.

### Requirements

- Java 25+
- Spring Boot 4.x
- [Codec](https://github.com/jwcarman/codec) 0.1.0+ for the typed API

## [0.1.0] - 2026-04-07

### Added

- **Core SPIs** (`substrate-core`)
  - `JournalSpi` -- ordered, append-only, replayable stream (byte[]-based)
  - `MailboxSpi` -- single-value distributed storage (byte[]-based)
  - `Notifier` -- fire-and-forget cross-node signaling
  - `NotifierSubscription` -- cancellable notification handler registration
  - In-memory implementations for testing and single-node deployments
  - Spring Boot auto-configuration with `@ConditionalOnMissingBean` fallbacks

- **Typed Core API** via [Codec](https://github.com/jwcarman/codec) integration
  - `Journal<T>` -- typed, key-bound journal with `JournalCursor<T>` for blocking reads
  - `Mailbox<T>` -- typed, key-bound mailbox with `poll(Duration)` for blocking reads
  - `JournalFactory` / `MailboxFactory` -- create typed instances from `CodecFactory`
  - `JournalCursor<T>` -- poll-based cursor with Notifier-driven wake-ups and backpressure
  - Semaphore-based nudge model with dedicated reader virtual threads

- **Journal backends** (one module per backend)
  - `substrate-journal-redis` -- Redis Streams
  - `substrate-journal-postgresql` -- PostgreSQL with BYTEA storage
  - `substrate-journal-hazelcast` -- Hazelcast Ringbuffer
  - `substrate-journal-nats` -- NATS JetStream
  - `substrate-journal-dynamodb` -- AWS DynamoDB
  - `substrate-journal-mongodb` -- MongoDB collections with TTL indexes
  - `substrate-journal-cassandra` -- Apache Cassandra with TIMEUUID ordering
  - `substrate-journal-rabbitmq` -- RabbitMQ Streams

- **Mailbox backends** (one module per backend)
  - `substrate-mailbox-redis` -- Redis GET/SET with TTL
  - `substrate-mailbox-postgresql` -- PostgreSQL with BYTEA storage
  - `substrate-mailbox-hazelcast` -- Hazelcast IMap with TTL
  - `substrate-mailbox-nats` -- NATS KV Store
  - `substrate-mailbox-dynamodb` -- AWS DynamoDB
  - `substrate-mailbox-mongodb` -- MongoDB collections with TTL indexes

- **Notifier backends** (one module per backend)
  - `substrate-notifier-redis` -- Redis Pub/Sub
  - `substrate-notifier-postgresql` -- PostgreSQL LISTEN/NOTIFY
  - `substrate-notifier-hazelcast` -- Hazelcast ITopic
  - `substrate-notifier-nats` -- NATS Core pub/sub
  - `substrate-notifier-rabbitmq` -- RabbitMQ fanout exchange
  - `substrate-notifier-sns` -- AWS SNS/SQS fan-out

- **BOM** (`substrate-bom`) for version alignment across all modules

[0.12.0]: https://github.com/jwcarman/substrate/releases/tag/0.12.0
[0.11.0]: https://github.com/jwcarman/substrate/releases/tag/0.11.0
[0.10.0]: https://github.com/jwcarman/substrate/releases/tag/0.10.0
[0.9.0]: https://github.com/jwcarman/substrate/releases/tag/0.9.0
[0.8.2]: https://github.com/jwcarman/substrate/releases/tag/0.8.2
[0.8.1]: https://github.com/jwcarman/substrate/releases/tag/0.8.1
[0.8.0]: https://github.com/jwcarman/substrate/releases/tag/0.8.0
[0.7.0]: https://github.com/jwcarman/substrate/releases/tag/0.7.0
[0.6.0]: https://github.com/jwcarman/substrate/releases/tag/0.6.0
[0.5.0]: https://github.com/jwcarman/substrate/releases/tag/0.5.0
[0.4.0]: https://github.com/jwcarman/substrate/releases/tag/0.4.0
[0.3.0]: https://github.com/jwcarman/substrate/releases/tag/0.3.0
[0.2.1]: https://github.com/jwcarman/substrate/releases/tag/0.2.1
[0.2.0]: https://github.com/jwcarman/substrate/releases/tag/0.2.0
[0.1.0]: https://github.com/jwcarman/substrate/releases/tag/0.1.0
