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
package org.jwcarman.substrate.dynamodb.mailbox;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.jwcarman.substrate.core.mailbox.AbstractMailboxSpi;
import org.jwcarman.substrate.mailbox.MailboxExpiredException;
import org.jwcarman.substrate.mailbox.MailboxFullException;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemResponse;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.ResourceInUseException;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

public class DynamoDbMailboxSpi extends AbstractMailboxSpi {

  private static final String FIELD_KEY = "key";
  private static final String FIELD_VALUE = "value";
  private static final String FIELD_TTL = "ttl";

  private final DynamoDbClient client;
  private final String tableName;

  public DynamoDbMailboxSpi(DynamoDbClient client, String prefix, String tableName) {
    super(prefix);
    this.client = client;
    this.tableName = tableName;
  }

  public void createTable() {
    try {
      client.createTable(b ->
          b.tableName(tableName)
              .keySchema(
                  KeySchemaElement.builder().attributeName(FIELD_KEY).keyType(KeyType.HASH).build())
              .attributeDefinitions(
                  AttributeDefinition.builder()
                      .attributeName(FIELD_KEY)
                      .attributeType(ScalarAttributeType.S)
                      .build())
              .provisionedThroughput(pt -> pt.readCapacityUnits(5L).writeCapacityUnits(5L)));
    } catch (ResourceInUseException _) {
      // table already exists
    }
  }

  @Override
  public void create(String key, Duration ttl) {
    Map<String, AttributeValue> item = new HashMap<>();
    item.put(FIELD_KEY, AttributeValue.builder().s(key).build());

    if (!ttl.isZero()) {
      item.put(FIELD_TTL, epochSecond(expiresAt(ttl)));
    }

    client.putItem(PutItemRequest.builder().tableName(tableName).item(item).build());
  }

  @Override
  public void deliver(String key, byte[] value) {
    try {
      client.updateItem(
          UpdateItemRequest.builder()
              .tableName(tableName)
              .key(Map.of(FIELD_KEY, AttributeValue.builder().s(key).build()))
              .updateExpression("SET #v = :val")
              .conditionExpression(
                  "attribute_exists(#k) AND attribute_not_exists(#v)"
                      + " AND (attribute_not_exists(#t) OR #t > :now)")
              .expressionAttributeNames(Map.of("#k", FIELD_KEY, "#v", FIELD_VALUE, "#t", FIELD_TTL))
              .expressionAttributeValues(
                  Map.of(
                      ":val", AttributeValue.builder().b(SdkBytes.fromByteArray(value)).build(),
                      ":now", epochSecond(Instant.now().getEpochSecond())))
              .build());
    } catch (ConditionalCheckFailedException _) {
      if (read(key).isPresent()) {
        throw new MailboxFullException(key);
      }
      throw new MailboxExpiredException(key);
    }
  }

  @Override
  public Optional<byte[]> get(String key) {
    Map<String, AttributeValue> item =
        read(key).orElseThrow(() -> new MailboxExpiredException(key));
    return Optional.ofNullable(item.get(FIELD_VALUE)).map(value -> value.b().asByteArray());
  }

  /**
   * Reads the item of a mailbox that hasn't expired. The read is strongly consistent: otherwise it
   * could miss a mailbox that was just created, and end its subscribers.
   */
  private Optional<Map<String, AttributeValue>> read(String key) {
    GetItemResponse response =
        client.getItem(
            GetItemRequest.builder()
                .tableName(tableName)
                .key(Map.of(FIELD_KEY, AttributeValue.builder().s(key).build()))
                .consistentRead(true)
                .build());
    return Optional.of(response.item()).filter(DynamoDbMailboxSpi::isLive);
  }

  /**
   * Returns whether there is an item, and its {@code ttl} is still to come. DynamoDB removes
   * expired items long after their time, and only if that is turned on for the table. An item
   * without a {@code ttl} never expires.
   */
  private static boolean isLive(Map<String, AttributeValue> item) {
    AttributeValue ttl = item.get(FIELD_TTL);
    return !item.isEmpty()
        && (ttl == null || Instant.now().getEpochSecond() < Long.parseLong(ttl.n()));
  }

  /**
   * Returns when a mailbox expires, in epoch seconds. Rounded up, so that a short TTL doesn't end
   * in the second in which it began.
   */
  private static long expiresAt(Duration ttl) {
    Instant now = Instant.now();
    long nowCeiling = now.getNano() == 0 ? now.getEpochSecond() : now.getEpochSecond() + 1;
    return nowCeiling + Math.max(1, ttl.toSeconds());
  }

  private static AttributeValue epochSecond(long value) {
    return AttributeValue.builder().n(Long.toString(value)).build();
  }

  @Override
  public void delete(String key) {
    client.deleteItem(
        DeleteItemRequest.builder()
            .tableName(tableName)
            .key(Map.of(FIELD_KEY, AttributeValue.builder().s(key).build()))
            .build());
  }

  @Override
  public boolean exists(String key) {
    return read(key).isPresent();
  }
}
