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
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jwcarman.substrate.core.journal.AbstractJournalSpi;
import org.jwcarman.substrate.core.journal.JournalIdOrder;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BatchWriteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryResponse;
import software.amazon.awssdk.services.dynamodb.model.ResourceInUseException;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.WriteRequest;

public class DynamoDbJournalSpi extends AbstractJournalSpi {

  private static final int BATCH_DELETE_SIZE = 25;
  private static final String FIELD_KEY = "key";
  private static final String FIELD_ENTRY_ID = "entry_id";
  private static final String FIELD_DATA = "data";
  private static final String FIELD_TIMESTAMP = "timestamp";
  private static final String FIELD_TTL = "ttl";
  private static final String COMPLETED_ENTRY_ID = "COMPLETED";
  private static final String EXPR_KEY_ALIAS = "#k";
  private static final String EXPR_KEY_PARAM = ":k";
  private static final String KEY_CONDITION_EXPRESSION = EXPR_KEY_ALIAS + " = " + EXPR_KEY_PARAM;

  private final DynamoDbClient client;
  private final String tableName;

  public DynamoDbJournalSpi(DynamoDbClient client, String prefix, String tableName) {
    super(prefix);
    this.client = client;
    this.tableName = tableName;
  }

  public void createTable() {
    try {
      client.createTable(b ->
          b.tableName(tableName)
              .keySchema(
                  KeySchemaElement.builder().attributeName(FIELD_KEY).keyType(KeyType.HASH).build(),
                  KeySchemaElement.builder()
                      .attributeName(FIELD_ENTRY_ID)
                      .keyType(KeyType.RANGE)
                      .build())
              .attributeDefinitions(
                  AttributeDefinition.builder()
                      .attributeName(FIELD_KEY)
                      .attributeType(ScalarAttributeType.S)
                      .build(),
                  AttributeDefinition.builder()
                      .attributeName(FIELD_ENTRY_ID)
                      .attributeType(ScalarAttributeType.S)
                      .build())
              .provisionedThroughput(pt -> pt.readCapacityUnits(5L).writeCapacityUnits(5L)));
    } catch (ResourceInUseException _) {
      // table already exists
    }
  }

  /** Does nothing: a journal exists from its first entry. */
  @Override
  public JournalRef create(String key, Duration inactivityTtl) {
    return JournalRef.untold(key);
  }

  @Override
  public String append(JournalRef journal, byte[] data, Duration ttl) {
    String key = journal.key();
    String entryId = generateEntryId();

    Map<String, AttributeValue> item = new HashMap<>();
    item.put(FIELD_KEY, AttributeValue.builder().s(key).build());
    item.put(FIELD_ENTRY_ID, AttributeValue.builder().s(entryId).build());
    item.put(FIELD_DATA, AttributeValue.builder().b(SdkBytes.fromByteArray(data)).build());
    item.put(FIELD_TIMESTAMP, AttributeValue.builder().s(Instant.now().toString()).build());

    if (ttl != null && !ttl.isZero()) {
      long ttlEpoch = Instant.now().plus(ttl).getEpochSecond();
      item.put(FIELD_TTL, AttributeValue.builder().n(String.valueOf(ttlEpoch)).build());
    }

    client.putItem(PutItemRequest.builder().tableName(tableName).item(item).build());
    return entryId;
  }

  @Override
  public Comparator<String> idOrder() {
    return JournalIdOrder.byUuidText();
  }

  @Override
  public List<RawJournalEntry> readAfter(JournalRef journal, String afterId) {
    String key = journal.key();
    List<RawJournalEntry> entries = new ArrayList<>();
    Map<String, AttributeValue> exclusiveStartKey = null;

    do {
      QueryRequest.Builder queryBuilder =
          QueryRequest.builder()
              .tableName(tableName)
              .keyConditionExpression("#k = :k AND " + FIELD_ENTRY_ID + " > :eid")
              .expressionAttributeNames(Map.of(EXPR_KEY_ALIAS, FIELD_KEY))
              .expressionAttributeValues(
                  Map.of(
                      EXPR_KEY_PARAM,
                      AttributeValue.builder().s(key).build(),
                      ":eid",
                      AttributeValue.builder().s(afterId).build()))
              .scanIndexForward(true);

      if (exclusiveStartKey != null) {
        queryBuilder.exclusiveStartKey(exclusiveStartKey);
      }

      QueryResponse response = client.query(queryBuilder.build());
      for (Map<String, AttributeValue> item : response.items()) {
        if (!COMPLETED_ENTRY_ID.equals(item.get(FIELD_ENTRY_ID).s())) {
          entries.add(mapItem(item, key));
        }
      }
      exclusiveStartKey =
          response.lastEvaluatedKey().isEmpty() ? null : response.lastEvaluatedKey();
    } while (exclusiveStartKey != null);

    return entries;
  }

  @Override
  public List<RawJournalEntry> readLast(JournalRef journal, int count) {
    String key = journal.key();
    List<RawJournalEntry> entries = new ArrayList<>();
    Map<String, AttributeValue> exclusiveStartKey = null;

    // DynamoDB ends a page at 1 MB whatever the limit says, so keep reading until there are enough.
    do {
      QueryRequest.Builder queryBuilder =
          QueryRequest.builder()
              .tableName(tableName)
              .keyConditionExpression(KEY_CONDITION_EXPRESSION)
              .expressionAttributeNames(Map.of(EXPR_KEY_ALIAS, FIELD_KEY))
              .expressionAttributeValues(
                  Map.of(EXPR_KEY_PARAM, AttributeValue.builder().s(key).build()))
              .scanIndexForward(false)
              .limit(withRoomForMarker(count));

      if (exclusiveStartKey != null) {
        queryBuilder.exclusiveStartKey(exclusiveStartKey);
      }

      QueryResponse response = client.query(queryBuilder.build());
      for (Map<String, AttributeValue> item : response.items()) {
        if (!COMPLETED_ENTRY_ID.equals(item.get(FIELD_ENTRY_ID).s())) {
          entries.add(mapItem(item, key));
        }
      }
      exclusiveStartKey =
          response.lastEvaluatedKey().isEmpty() ? null : response.lastEvaluatedKey();
    } while (exclusiveStartKey != null && entries.size() < count);

    if (entries.size() > count) {
      entries = entries.subList(0, count);
    }
    Collections.reverse(entries);
    return entries;
  }

  @Override
  public void complete(JournalRef journal, Duration retentionTtl) {
    String key = journal.key();
    Map<String, AttributeValue> item = new HashMap<>();
    item.put(FIELD_KEY, AttributeValue.builder().s(key).build());
    item.put(FIELD_ENTRY_ID, AttributeValue.builder().s(COMPLETED_ENTRY_ID).build());
    item.put(FIELD_TIMESTAMP, AttributeValue.builder().s(Instant.now().toString()).build());

    if (retentionTtl != null && !retentionTtl.isZero()) {
      long ttlEpoch = Instant.now().plus(retentionTtl).getEpochSecond();
      item.put(FIELD_TTL, AttributeValue.builder().n(String.valueOf(ttlEpoch)).build());
    }

    client.putItem(PutItemRequest.builder().tableName(tableName).item(item).build());
  }

  @Override
  public boolean isComplete(JournalRef journal) {
    String key = journal.key();
    QueryResponse response =
        client.query(
            QueryRequest.builder()
                .tableName(tableName)
                .keyConditionExpression("#k = :k AND " + FIELD_ENTRY_ID + " = :eid")
                .expressionAttributeNames(Map.of(EXPR_KEY_ALIAS, FIELD_KEY))
                .expressionAttributeValues(
                    Map.of(
                        EXPR_KEY_PARAM,
                        AttributeValue.builder().s(key).build(),
                        ":eid",
                        AttributeValue.builder().s(COMPLETED_ENTRY_ID).build()))
                .limit(1)
                .build());
    return !response.items().isEmpty();
  }

  @Override
  public boolean delete(JournalRef journal) {
    String key = journal.key();
    Map<String, AttributeValue> exclusiveStartKey = null;

    do {
      QueryRequest.Builder queryBuilder =
          QueryRequest.builder()
              .tableName(tableName)
              .keyConditionExpression(KEY_CONDITION_EXPRESSION)
              .expressionAttributeValues(
                  Map.of(EXPR_KEY_PARAM, AttributeValue.builder().s(key).build()))
              .projectionExpression("#k, " + FIELD_ENTRY_ID)
              .expressionAttributeNames(Map.of(EXPR_KEY_ALIAS, FIELD_KEY));

      if (exclusiveStartKey != null) {
        queryBuilder.exclusiveStartKey(exclusiveStartKey);
      }

      QueryResponse response = client.query(queryBuilder.build());
      List<Map<String, AttributeValue>> items = response.items();

      for (int i = 0; i < items.size(); i += BATCH_DELETE_SIZE) {
        List<WriteRequest> writeRequests =
            items.subList(i, Math.min(i + BATCH_DELETE_SIZE, items.size())).stream()
                .map(item ->
                    WriteRequest.builder()
                        .deleteRequest(b ->
                            b.key(
                                Map.of(
                                    FIELD_KEY, item.get(FIELD_KEY),
                                    FIELD_ENTRY_ID, item.get(FIELD_ENTRY_ID))))
                        .build())
                .toList();

        client.batchWriteItem(
            BatchWriteItemRequest.builder().requestItems(Map.of(tableName, writeRequests)).build());
      }

      exclusiveStartKey =
          response.lastEvaluatedKey().isEmpty() ? null : response.lastEvaluatedKey();
    } while (exclusiveStartKey != null);
    return true;
  }

  @Override
  public Optional<JournalRef> find(String key) {
    return exists(key) ? Optional.of(JournalRef.untold(key)) : Optional.empty();
  }

  private boolean exists(String key) {
    QueryResponse response =
        client.query(
            QueryRequest.builder()
                .tableName(tableName)
                .keyConditionExpression(KEY_CONDITION_EXPRESSION)
                .expressionAttributeNames(Map.of(EXPR_KEY_ALIAS, FIELD_KEY))
                .expressionAttributeValues(
                    Map.of(EXPR_KEY_PARAM, AttributeValue.builder().s(key).build()))
                .projectionExpression("#k")
                .limit(1)
                .build());
    return !response.items().isEmpty();
  }

  /** One more than {@code count}, for the completion marker, without overflowing. */
  private static int withRoomForMarker(int count) {
    return count == Integer.MAX_VALUE ? count : count + 1;
  }

  private RawJournalEntry mapItem(Map<String, AttributeValue> item, String key) {
    byte[] data =
        item.containsKey(FIELD_DATA) ? item.get(FIELD_DATA).b().asByteArray() : new byte[0];
    Instant timestamp = Instant.parse(item.get(FIELD_TIMESTAMP).s());
    return new RawJournalEntry(item.get(FIELD_ENTRY_ID).s(), key, data, timestamp);
  }
}
