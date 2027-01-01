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
package org.jwcarman.substrate.dynamodb;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.DescribeTableRequest;
import software.amazon.awssdk.services.dynamodb.model.DescribeTableResponse;
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndexDescription;
import software.amazon.awssdk.services.dynamodb.model.IndexStatus;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.TableDescription;
import software.amazon.awssdk.services.dynamodb.model.TableStatus;

public final class JournalTableMocks {

  private JournalTableMocks() {}

  /** A client that has a table for journals, and can do nothing else. */
  public static DynamoDbClient clientWithTable() {
    TableDescription table =
        TableDescription.builder()
            .tableStatus(TableStatus.ACTIVE)
            .attributeDefinitions(
                attribute("p", ScalarAttributeType.S),
                attribute("n", ScalarAttributeType.N),
                attribute("shard", ScalarAttributeType.N),
                attribute("due", ScalarAttributeType.N))
            .keySchema(part("p", KeyType.HASH), part("n", KeyType.RANGE))
            .globalSecondaryIndexes(
                GlobalSecondaryIndexDescription.builder()
                    .indexName("due")
                    .indexStatus(IndexStatus.ACTIVE)
                    .keySchema(part("shard", KeyType.HASH), part("due", KeyType.RANGE))
                    .build())
            .build();
    DynamoDbClient client = mock(DynamoDbClient.class);
    when(client.describeTable(any(DescribeTableRequest.class)))
        .thenReturn(DescribeTableResponse.builder().table(table).build());
    return client;
  }

  private static AttributeDefinition attribute(String name, ScalarAttributeType type) {
    return AttributeDefinition.builder().attributeName(name).attributeType(type).build();
  }

  private static KeySchemaElement part(String name, KeyType type) {
    return KeySchemaElement.builder().attributeName(name).keyType(type).build();
  }
}
