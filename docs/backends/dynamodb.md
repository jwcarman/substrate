# DynamoDB

`substrate-dynamodb` stores all three primitives in DynamoDB tables. It has no notifier of its
own; on AWS, pair it with [`substrate-sns`](sns.md).

```xml
<dependency>
    <groupId>org.jwcarman.substrate</groupId>
    <artifactId>substrate-dynamodb</artifactId>
</dependency>
```

## What it needs

- **A `DynamoDbClient` bean** (AWS SDK v2). Spring Boot does not create one; define it:

    ```java
    @Bean
    DynamoDbClient dynamoDbClient() {
      return DynamoDbClient.create(); // region and credentials from the default AWS chain
    }
    ```

- **IAM permissions** for the tables below:
    - `GetItem`, `PutItem`, `UpdateItem`, `DeleteItem`, `BatchWriteItem` and `Query` on the tables,
      and `Query` on the journal table's index (`table/substrate_journals/index/due`);
    - `CreateTable` and `DescribeTable`, unless you create the tables yourself. Without
      `DescribeTable`, the journal table isn't checked at startup, and a warning says so.

## Tables

| Primitive | Table | Key |
|---|---|---|
| Atom | `substrate_atoms` | partition key `pk` |
| Journal | `substrate_journals` | partition key `p`, sort key `n` (number), and the index `due` |
| Mailbox | `substrate_mailbox` | partition key `key` |

With `auto-create-table` (the default), each table is created at startup if it doesn't exist. The
journal table gets on-demand capacity: you pay for each request, and there is no upper limit on the
bill. The other two get 5 read and 5 write capacity units, which are soon used up. For
production, create the tables yourself with the capacity mode you want, and set `auto-create-table` to
`false`. This creates the journal table:

```bash
aws dynamodb create-table --table-name substrate_journals \
    --billing-mode PAY_PER_REQUEST \
    --attribute-definitions AttributeName=p,AttributeType=S AttributeName=n,AttributeType=N \
        AttributeName=shard,AttributeType=N AttributeName=due,AttributeType=N \
    --key-schema AttributeName=p,KeyType=HASH AttributeName=n,KeyType=RANGE \
    --global-secondary-indexes \
        'IndexName=due,KeySchema=[{AttributeName=shard,KeyType=HASH},{AttributeName=due,KeyType=RANGE}],Projection={ProjectionType=KEYS_ONLY}'
```

The application doesn't start if the journal table has other keys or no such index.

## Enable TTL on the atom and mailbox tables { #enable-ttl-on-every-table }

!!! warning "Substrate does not turn on DynamoDB's TTL"
    Each atom and mailbox stores its expiry, in epoch seconds, in an attribute named `ttl`, but the
    module does not enable DynamoDB's Time to Live feature on the tables, and the sweeper doesn't
    remove atoms and mailboxes. Enable TTL on the `ttl` attribute of these two tables yourself;
    otherwise expired atoms and mailboxes are never deleted:

    ```bash
    aws dynamodb update-time-to-live --table-name substrate_atoms \
        --time-to-live-specification "Enabled=true, AttributeName=ttl"
    ```

Even with TTL enabled, DynamoDB deletes expired items in the background, typically within a few
days. Until then:

- atoms are already treated as expired, because reads compare `ttl` with the current time, but
  an expired atom's name stays taken: `create` on it throws `AtomAlreadyExistsException`;
- mailboxes are already treated as expired too. Their lifetime is rounded up to a whole second, so
  one can last up to a second longer than you asked for.

Journals don't need it: [the sweeper](../guides/operating.md#sweeping) removes them once they have
ended. Until then, entries whose TTL has run out are no longer returned, but stay stored, and somebody who reads
the journal from its start pays for reading past them. **Enable TTL on the journal table too if you have
journals that go on for long.** DynamoDB then deletes such entries free of charge, some time after both
their own TTL and the journal's inactivity TTL, counted from when they were appended, have run out.

## Journals

Journals keep the whole [lifecycle](../primitives/journal.md#lifecycle-at-a-glance). Each entry is an
item with a number, one higher than the one before, and is stored only if that number is still free.
So an append is a single write. An append that the AWS client sends again after a lost answer is
stored once.

- **Appends to one journal take turns**, each as long as a request to DynamoDB. At 4 to 8 ms that
  makes some 120 to 250 a second for each journal, however many threads or nodes append. Journals
  don't wait for each other. To append more, use more journals or [another backend](index.md).
- **One journal can take about 1 MB a second**, because DynamoDB limits a partition to 1,000 write units
  a second. That makes some 100 entries of 10 kB, or 2 of 400 kB. Beyond that, `append` slows down and
  then throws.
- **An entry can have up to about 400 kB**, DynamoDB's limit for an item. `append` throws the client's
  `DynamoDbException` for a larger one, and the journal can still be used.
- **Journals expire by the clocks of your application's nodes**, since DynamoDB has none to ask. The
  clocks should agree to within a second.
- **Journals don't take part in DynamoDB transactions** of your own.

### What it costs

| Operation | Requests |
|---|---|
| `append` | One write: 1 write unit for each kB. Each time that another node is faster, one more and a query. |
| Waiting for entries | One strongly consistent query each time that the journal is read, at least one read unit. Subscribers on one node share it. |
| `create` | Two writes, and one for the index. |
| `complete` | Two writes. |
| `delete` | Two writes, and then what the end of a journal costs. |
| The end of a journal | The sweeper reads all items that are still stored, and deletes them with one write for each kB. |
| A journal that goes on | The sweeper of each node looks at it when its inactivity TTL has passed, but every 5 minutes at most: a read, a query and a write. |

How often a journal is read while nothing happens depends on the notifier; see
[what each subscription costs](../guides/operating.md#what-each-subscription-costs).

### Deleting

A journal is gone for everybody as soon as `delete` returns. Its entries stay stored, but can't be read,
until the sweeper removes them: most of them a minute or two later, and what was written in the last
minute an hour later. For a large journal the sweeper may need several runs. If you turn it off, they stay.

## Configuration

| Property | Default | Meaning |
|---|---|---|
| `substrate.dynamodb.atom.enabled` | `true` | Serve Atom from DynamoDB. |
| `substrate.dynamodb.atom.prefix` | `substrate:atom:` | Key prefix for atoms. |
| `substrate.dynamodb.atom.table-name` | `substrate_atoms` | The atom table. |
| `substrate.dynamodb.atom.auto-create-table` | `true` | Create the table at startup. |
| `substrate.dynamodb.journal.enabled` | `true` | Serve Journal from DynamoDB. |
| `substrate.dynamodb.journal.prefix` | `substrate:journal:` | Key prefix for journals. |
| `substrate.dynamodb.journal.table-name` | `substrate_journals` | The journal table. |
| `substrate.dynamodb.journal.auto-create-table` | `true` | Create the table and its index at startup, and wait until they are ready. |
| `substrate.dynamodb.mailbox.enabled` | `true` | Serve Mailbox from DynamoDB. |
| `substrate.dynamodb.mailbox.prefix` | `substrate:mailbox:` | Key prefix for mailboxes. |
| `substrate.dynamodb.mailbox.table-name` | `substrate_mailbox` | The mailbox table. |
| `substrate.dynamodb.mailbox.auto-create-table` | `true` | Create the table at startup. |
| `substrate.dynamodb.mailbox.default-ttl` | `5m` | Not used; each mailbox's TTL comes from `create`. |

## Local development

LocalStack provides DynamoDB locally; Substrate's tests use `localstack/localstack:3.8`.

```bash
docker run -p 4566:4566 localstack/localstack:3.8
```

```java
@Bean
DynamoDbClient dynamoDbClient() {
  return DynamoDbClient.builder()
      .endpointOverride(URI.create("http://localhost:4566"))
      .region(Region.US_EAST_1)
      .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
      .build();
}
```
