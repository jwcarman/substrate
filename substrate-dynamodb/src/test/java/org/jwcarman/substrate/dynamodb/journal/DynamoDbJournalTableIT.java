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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatNoException;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.dynamodb.DynamoDbTestContainer;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.IndexStatus;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.dynamodb.model.TableDescription;
import software.amazon.awssdk.services.dynamodb.model.TableStatus;

@DisplayNameGeneration(ReplaceUnderscores.class)
class DynamoDbJournalTableIT {

  private static final Duration LONG = Duration.ofMinutes(10);
  private static final DynamoDbClient CLIENT = DynamoDbTestContainer.client();

  private final String name = "table-" + UUID.randomUUID();
  private final DynamoDbJournalSpi spi = new DynamoDbJournalSpi(CLIENT, "table:", name);

  @Test
  void is_ready_once_it_is_created_and_has_on_demand_capacity() {
    spi.createTable();

    TableDescription table = CLIENT.describeTable(request -> request.tableName(name)).table();
    assertThat(table.tableStatus()).isEqualTo(TableStatus.ACTIVE);
    assertThat(table.billingModeSummary().billingMode()).isEqualTo(BillingMode.PAY_PER_REQUEST);
    assertThat(table.globalSecondaryIndexes())
        .singleElement()
        .satisfies(index -> assertThat(index.indexStatus()).isEqualTo(IndexStatus.ACTIVE));
  }

  @Test
  void can_be_there_already() {
    spi.createTable();

    assertThatNoException().isThrownBy(spi::createTable);
    assertThatNoException().isThrownBy(spi::checkTable);
  }

  @Test
  void that_is_not_there_is_an_error() {
    assertThatExceptionOfType(IllegalStateException.class)
        .isThrownBy(spi::checkTable)
        .withMessageContaining(name)
        .withMessageContaining("doesn't exist");
  }

  @Test
  void of_an_earlier_version_is_an_error() {
    create("key", "entry_id", ScalarAttributeType.S);

    assertThatExceptionOfType(IllegalStateException.class)
        .isThrownBy(spi::createTable)
        .withMessageContaining(name)
        .withMessageContaining("substrate.dynamodb.journal.table-name");
  }

  @Test
  void whose_sort_key_is_text_is_an_error() {
    create("p", "n", ScalarAttributeType.S);

    assertThatExceptionOfType(IllegalStateException.class).isThrownBy(spi::checkTable);
  }

  @Test
  void without_the_index_is_an_error() {
    create("p", "n", ScalarAttributeType.N);

    assertThatExceptionOfType(IllegalStateException.class)
        .isThrownBy(spi::checkTable)
        .withMessageContaining("index");
  }

  /** DynamoDB's own expiry must not remove the link that ended a journal before its entries. */
  @Test
  void has_an_expiry_for_nothing_but_entries_with_a_ttl() {
    spi.createTable();
    JournalRef journal = spi.create("table:journal", LONG);
    spi.append(journal, new byte[1], Duration.ofMinutes(20));
    spi.append(journal, new byte[1], Duration.ZERO);
    spi.complete(journal, LONG);
    spi.delete(journal);

    List<Map<String, AttributeValue>> expiring =
        CLIENT.scan(scan -> scan.tableName(name)).items().stream()
            .filter(item -> item.containsKey("ttl"))
            .toList();
    assertThat(expiring)
        .singleElement()
        .satisfies(item -> {
          assertThat(item.get("kind").s()).isEqualTo("entry");
          long end = Long.parseLong(item.get("time").n()) / 1_000 + 20 * 60 + 3_600;
          assertThat(Long.parseLong(item.get("ttl").n())).isBetween(end, end + 2);
        });
  }

  private void create(String partition, String sort, ScalarAttributeType sortType) {
    CLIENT.createTable(request ->
        request
            .tableName(name)
            .billingMode(BillingMode.PAY_PER_REQUEST)
            .attributeDefinitions(
                AttributeDefinition.builder()
                    .attributeName(partition)
                    .attributeType(ScalarAttributeType.S)
                    .build(),
                AttributeDefinition.builder().attributeName(sort).attributeType(sortType).build())
            .keySchema(
                KeySchemaElement.builder().attributeName(partition).keyType(KeyType.HASH).build(),
                KeySchemaElement.builder().attributeName(sort).keyType(KeyType.RANGE).build()));
  }
}
