# RabbitMQ

`substrate-rabbitmq` provides a notifier that uses a fanout exchange. Pair it with a storage backend
that has no notifier of its own, such as MongoDB or Cassandra. It stores nothing itself: atoms,
journals and mailboxes need [another module](index.md).

```xml
<dependency>
    <groupId>org.jwcarman.substrate</groupId>
    <artifactId>substrate-rabbitmq</artifactId>
</dependency>
```

## What it needs

Spring AMQP's `ConnectionFactory` and `RabbitTemplate`, which Spring Boot creates from
`spring.rabbitmq.*` (`substrate-rabbitmq` brings `spring-boot-starter-rabbitmq`).

RabbitMQ 4 is what Substrate's tests run against.

## The notifier

The notifier declares a durable fanout exchange, `substrate-notify`. Each node declares its own
exclusive queue bound to it, named after the exchange with a random suffix, so every node receives
every notification. A node's queue disappears when it disconnects and is declared again when it
reconnects; notifications sent in between are missed, and subscriptions catch up on their next
re-read.

## Journals before 0.13.0

Up to 0.12.0 the module also stored journals in RabbitMQ Streams. Use another backend for them now.
An application that still sets a `substrate.rabbitmq.journal.*` property doesn't start, unless
`substrate.rabbitmq.journal.enabled` is `false`.

## Configuration

| Property | Default | Meaning |
|---|---|---|
| `substrate.rabbitmq.notifier.enabled` | `true` | Use RabbitMQ as the notifier. |
| `substrate.rabbitmq.notifier.exchange-name` | `substrate-notify` | The fanout exchange. |

## Local development

```bash
docker run -p 5672:5672 -p 15672:15672 rabbitmq:4-management
```
