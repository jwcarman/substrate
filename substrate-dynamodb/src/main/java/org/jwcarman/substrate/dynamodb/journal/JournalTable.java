/*
 * Copyright © 2026 James Carman
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.jwcarman.substrate.dynamodb.journal;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.LockSupport;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BatchWriteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.DeleteRequest;
import software.amazon.awssdk.services.dynamodb.model.DescribeTableRequest;
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndex;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.Projection;
import software.amazon.awssdk.services.dynamodb.model.ProjectionType;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.ResourceInUseException;
import software.amazon.awssdk.services.dynamodb.model.ReturnValuesOnConditionCheckFailure;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.TableStatus;
import software.amazon.awssdk.services.dynamodb.model.WriteRequest;

/** The table that holds all journals, and the requests that go to it. */
final class JournalTable {

  /** The partition key: a journal's key, or what begins with one of the prefixes below. */
  static final String PARTITION = "p";

  /** The sort key. */
  static final String NUMBER = "n";

  static final String SHARD = "shard";
  static final String DUE = "due";

  /** Finds the journals that it is time to look at again. */
  static final String DUE_INDEX = "due";

  private static final String ENTRIES = "entries:";

  private static final int DELETES_AT_ONCE = 25;
  private static final int MOST_TRIES = 10;
  private static final Duration FIRST_PAUSE = Duration.ofMillis(50);
  private static final Duration LONGEST_PAUSE = Duration.ofSeconds(1);
  private static final Duration STARTUP_PAUSE = Duration.ofMillis(200);
  private static final int STARTUP_TRIES = 600;

  private final DynamoDbClient client;
  private final String name;

  JournalTable(DynamoDbClient client, String name) {
    this.client = client;
    this.name = name;
  }

  static AttributeValue number(long value) {
    return AttributeValue.fromN(Long.toString(value));
  }

  /** Returns a number of an item, or 0 if it has none. */
  static long numberIn(Map<String, AttributeValue> item, String attribute) {
    AttributeValue value = item.get(attribute);
    return value == null ? 0 : Long.parseLong(value.n());
  }

  static Map<String, AttributeValue> key(String partition, long number) {
    return Map.of(PARTITION, AttributeValue.fromS(partition), NUMBER, number(number));
  }

  DynamoDbClient client() {
    return client;
  }

  String name() {
    return name;
  }

  /** Creates the table if it isn't there, and waits until it can be used. */
  void create() {
    try {
      client.createTable(
          CreateTableRequest.builder()
              .tableName(name)
              .billingMode(BillingMode.PAY_PER_REQUEST)
              .attributeDefinitions(
                  attribute(PARTITION, ScalarAttributeType.S),
                  attribute(NUMBER, ScalarAttributeType.N),
                  attribute(SHARD, ScalarAttributeType.N),
                  attribute(DUE, ScalarAttributeType.N))
              .keySchema(part(PARTITION, KeyType.HASH), part(NUMBER, KeyType.RANGE))
              .globalSecondaryIndexes(
                  GlobalSecondaryIndex.builder()
                      .indexName(DUE_INDEX)
                      .keySchema(part(SHARD, KeyType.HASH), part(DUE, KeyType.RANGE))
                      .projection(
                          Projection.builder().projectionType(ProjectionType.KEYS_ONLY).build())
                      .build())
              .build());
    } catch (ResourceInUseException _) {
      // It is there already, or another node is creating it.
    }
    DescribeTableRequest describe = DescribeTableRequest.builder().tableName(name).build();
    for (int i = 0; i < STARTUP_TRIES; i++) {
      if (client.describeTable(describe).table().tableStatus() == TableStatus.ACTIVE) {
        return;
      }
      pause(STARTUP_PAUSE);
    }
    throw new IllegalStateException("DynamoDB table '" + name + "' isn't ready");
  }

  private static AttributeDefinition attribute(String attribute, ScalarAttributeType type) {
    return AttributeDefinition.builder().attributeName(attribute).attributeType(type).build();
  }

  private static KeySchemaElement part(String attribute, KeyType type) {
    return KeySchemaElement.builder().attributeName(attribute).keyType(type).build();
  }

  /** Stores an item if its key is free. If it isn't, returns the item that is there. */
  Optional<Map<String, AttributeValue>> putIfFree(
      String partition, long number, Map<String, AttributeValue> attributes) {
    Map<String, AttributeValue> item = new HashMap<>(attributes);
    item.putAll(key(partition, number));
    try {
      client.putItem(
          PutItemRequest.builder()
              .tableName(name)
              .item(item)
              .conditionExpression("attribute_not_exists(" + PARTITION + ")")
              .returnValuesOnConditionCheckFailure(ReturnValuesOnConditionCheckFailure.ALL_OLD)
              .build());
      return Optional.empty();
    } catch (ConditionalCheckFailedException e) {
      return Optional.of(e.item());
    }
  }

  /**
   * Stores a link if its number is free.
   *
   * @return the link that has the number now. It is the given one also if it was stored before:
   *     when an answer is lost, the client asks again.
   */
  JournalLink add(String token, JournalLink link) {
    return putIfFree(ENTRIES + token, link.number(), link.toItem())
        .map(JournalLink::of)
        .orElse(link);
  }

  /** Links that were read together, and whether there are more of them. */
  record Page(List<JournalLink> links, boolean hasMore) {}

  /**
   * Reads links, as many as fit in an answer.
   *
   * @param from the lowest number to read
   * @param to the highest number to read
   * @param ascending whether to begin with the lowest
   */
  Page links(String token, long from, long to, boolean ascending, int limit) {
    if (from > to) {
      return new Page(List.of(), false);
    }
    QueryResponse response =
        client.query(between(token, from, to).scanIndexForward(ascending).limit(limit).build());
    return new Page(
        response.items().stream().map(JournalLink::of).toList(), response.hasLastEvaluatedKey());
  }

  private QueryRequest.Builder between(String token, long from, long to) {
    return QueryRequest.builder()
        .tableName(name)
        .consistentRead(true)
        .keyConditionExpression("#p = :p AND #n BETWEEN :from AND :to")
        .expressionAttributeNames(Map.of("#p", PARTITION, "#n", NUMBER))
        .expressionAttributeValues(
            Map.of(
                ":p", AttributeValue.fromS(ENTRIES + token),
                ":from", number(from),
                ":to", number(to)));
  }

  /**
   * Removes links, the oldest first, up to one that isn't old enough.
   *
   * @param to the highest number to remove
   * @param writtenBefore a time in milliseconds
   */
  void removeLinks(String token, long to, long writtenBefore) {
    if (to < 1) {
      return;
    }
    QueryRequest request =
        between(token, 1, to)
            .projectionExpression("#p, #n, #time")
            .expressionAttributeNames(
                Map.of("#p", PARTITION, "#n", NUMBER, "#time", JournalLink.TIME))
            .build();
    boolean more = true;
    while (more) {
      QueryResponse response = client.query(request);
      List<Map<String, AttributeValue>> keys =
          response.items().stream()
              .takeWhile(item -> numberIn(item, JournalLink.TIME) < writtenBefore)
              .map(item -> Map.of(PARTITION, item.get(PARTITION), NUMBER, item.get(NUMBER)))
              .toList();
      for (int i = 0; i < keys.size(); i += DELETES_AT_ONCE) {
        remove(keys.subList(i, Math.min(i + DELETES_AT_ONCE, keys.size())));
      }
      more = response.hasLastEvaluatedKey() && keys.size() == response.items().size();
      request = request.toBuilder().exclusiveStartKey(response.lastEvaluatedKey()).build();
    }
  }

  private void remove(List<Map<String, AttributeValue>> keys) {
    List<WriteRequest> left = new ArrayList<>();
    for (Map<String, AttributeValue> key : keys) {
      left.add(
          WriteRequest.builder().deleteRequest(DeleteRequest.builder().key(key).build()).build());
    }
    Duration pause = FIRST_PAUSE;
    for (int i = 0; i < MOST_TRIES; i++) {
      left =
          client
              .batchWriteItem(
                  BatchWriteItemRequest.builder().requestItems(Map.of(name, left)).build())
              .unprocessedItems()
              .getOrDefault(name, List.of());
      if (left.isEmpty()) {
        return;
      }
      pause(pause);
      pause = pause.multipliedBy(2);
      if (pause.compareTo(LONGEST_PAUSE) > 0) {
        pause = LONGEST_PAUSE;
      }
    }
    throw new IllegalStateException(
        "DynamoDB didn't delete %d items of table '%s' in %d tries"
            .formatted(left.size(), name, MOST_TRIES));
  }

  private static void pause(Duration duration) {
    LockSupport.parkNanos(duration.toNanos());
    if (Thread.currentThread().isInterrupted()) {
      throw new IllegalStateException("Interrupted while waiting for DynamoDB");
    }
  }
}
