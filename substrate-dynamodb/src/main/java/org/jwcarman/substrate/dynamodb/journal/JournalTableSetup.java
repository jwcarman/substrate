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
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.DescribeTableRequest;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndex;
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndexDescription;
import software.amazon.awssdk.services.dynamodb.model.IndexStatus;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.Projection;
import software.amazon.awssdk.services.dynamodb.model.ProjectionType;
import software.amazon.awssdk.services.dynamodb.model.ResourceInUseException;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.TableDescription;
import software.amazon.awssdk.services.dynamodb.model.TableStatus;

/** Creates the table for journals, and finds out at startup if it is a wrong one. */
final class JournalTableSetup {

  private static final Logger log = LoggerFactory.getLogger(JournalTableSetup.class);

  private static final Duration PAUSE = Duration.ofMillis(200);
  private static final int TRIES = 600;

  private static final List<KeySchemaElement> KEYS =
      List.of(part(JournalTable.PARTITION, KeyType.HASH), part(JournalTable.NUMBER, KeyType.RANGE));
  private static final List<KeySchemaElement> INDEX_KEYS =
      List.of(part(JournalTable.SHARD, KeyType.HASH), part(JournalTable.DUE, KeyType.RANGE));
  private static final List<AttributeDefinition> ATTRIBUTES =
      List.of(
          attribute(JournalTable.PARTITION, ScalarAttributeType.S),
          attribute(JournalTable.NUMBER, ScalarAttributeType.N),
          attribute(JournalTable.SHARD, ScalarAttributeType.N),
          attribute(JournalTable.DUE, ScalarAttributeType.N));

  private final DynamoDbClient client;
  private final String name;

  JournalTableSetup(DynamoDbClient client, String name) {
    this.client = client;
    this.name = name;
  }

  private static KeySchemaElement part(String attribute, KeyType type) {
    return KeySchemaElement.builder().attributeName(attribute).keyType(type).build();
  }

  private static AttributeDefinition attribute(String attribute, ScalarAttributeType type) {
    return AttributeDefinition.builder().attributeName(attribute).attributeType(type).build();
  }

  /** Creates the table if it isn't there, and waits until it and its index can be used. */
  void create() {
    try {
      if (describe().isEmpty()) {
        requestTable();
      }
      for (int i = 0; i < TRIES; i++) {
        Optional<TableDescription> table =
            describe().filter(found -> found.tableStatus() != TableStatus.CREATING);
        if (table.isPresent() && index(table.get()).indexStatus() != IndexStatus.CREATING) {
          return;
        }
        JournalTable.pause(PAUSE);
      }
    } catch (DynamoDbException e) {
      if (!isDenied(e)) {
        throw e;
      }
      warn(e);
      return;
    }
    throw new IllegalStateException("DynamoDB table '" + name + "' isn't ready");
  }

  private static boolean isDenied(DynamoDbException e) {
    return e.awsErrorDetails() != null
        && "AccessDeniedException".equals(e.awsErrorDetails().errorCode());
  }

  /** Checks the table. If that isn't possible, only a warning says so. */
  void check() {
    Optional<TableDescription> table;
    try {
      table = describe();
    } catch (SdkException e) {
      warn(e);
      return;
    }
    index(
        table.orElseThrow(() ->
            new IllegalStateException(
                "DynamoDB table '%s' for journals doesn't exist. Create it, or set".formatted(name)
                    + " substrate.dynamodb.journal.auto-create-table to true.")));
  }

  private void warn(SdkException e) {
    log.warn(
        "DynamoDB table '{}' for journals isn't checked, and not created if it is missing. Allow"
            + " dynamodb:DescribeTable on it to have it checked. {}",
        name,
        e.getMessage());
  }

  private Optional<TableDescription> describe() {
    try {
      return Optional.of(
          client.describeTable(DescribeTableRequest.builder().tableName(name).build()).table());
    } catch (ResourceNotFoundException _) {
      return Optional.empty();
    }
  }

  private void requestTable() {
    try {
      client.createTable(
          CreateTableRequest.builder()
              .tableName(name)
              .billingMode(BillingMode.PAY_PER_REQUEST)
              .attributeDefinitions(ATTRIBUTES)
              .keySchema(KEYS)
              .globalSecondaryIndexes(
                  GlobalSecondaryIndex.builder()
                      .indexName(JournalTable.DUE_INDEX)
                      .keySchema(INDEX_KEYS)
                      .projection(
                          Projection.builder().projectionType(ProjectionType.KEYS_ONLY).build())
                      .build())
              .build());
    } catch (ResourceInUseException _) {
      // Another node is creating it.
    } catch (DynamoDbException e) {
      if (!isDenied(e)) {
        throw e;
      }
      throw new IllegalStateException(
          "DynamoDB table '%s' for journals doesn't exist, and the application isn't allowed to create"
                  .formatted(name)
              + " it. Create it yourself, or allow dynamodb:CreateTable.",
          e);
    }
  }

  /** Returns the index of a table, if that is one for journals. */
  private GlobalSecondaryIndexDescription index(TableDescription table) {
    Map<String, ScalarAttributeType> types =
        table.attributeDefinitions().stream()
            .collect(
                Collectors.toMap(
                    AttributeDefinition::attributeName, AttributeDefinition::attributeType));
    boolean keysAreRight =
        table.keySchema().equals(KEYS)
            && types.get(JournalTable.PARTITION) == ScalarAttributeType.S
            && types.get(JournalTable.NUMBER) == ScalarAttributeType.N;
    if (!keysAreRight) {
      throw new IllegalStateException(
          "DynamoDB table '%s' has other keys than one for journals, such as a table of an earlier"
                  .formatted(name)
              + " version. Choose another name with substrate.dynamodb.journal.table-name.");
    }
    return table.globalSecondaryIndexes().stream()
        .filter(index -> index.indexName().equals(JournalTable.DUE_INDEX))
        .filter(index -> index.keySchema().equals(INDEX_KEYS))
        .filter(_ ->
            types.get(JournalTable.SHARD) == ScalarAttributeType.N
                && types.get(JournalTable.DUE) == ScalarAttributeType.N)
        .findFirst()
        .orElseThrow(() ->
            new IllegalStateException(
                "DynamoDB table '%s' for journals has no index named '%s' with the keys '%s' and '%s', both numbers."
                    .formatted(
                        name, JournalTable.DUE_INDEX, JournalTable.SHARD, JournalTable.DUE)));
  }
}
