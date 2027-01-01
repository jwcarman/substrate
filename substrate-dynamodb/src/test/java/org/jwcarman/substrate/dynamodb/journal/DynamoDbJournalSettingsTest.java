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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.jwcarman.substrate.dynamodb.DynamoDbAutoConfiguration;
import org.jwcarman.substrate.dynamodb.DynamoDbProperties;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.properties.source.InvalidConfigurationPropertyValueException;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest;
import software.amazon.awssdk.services.dynamodb.model.DescribeTableRequest;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;

@ExtendWith(OutputCaptureExtension.class)
@DisplayNameGeneration(ReplaceUnderscores.class)
class DynamoDbJournalSettingsTest {

  private static final String NO_TABLES = "substrate.dynamodb.journal.auto-create-table=false";

  private final DynamoDbClient client = mock(DynamoDbClient.class);

  private final ApplicationContextRunner contextRunner =
      new ApplicationContextRunner()
          .withBean(DynamoDbClient.class, () -> client)
          .withConfiguration(
              AutoConfigurations.of(
                  DynamoDbAutoConfiguration.class, DynamoDbJournalAutoConfiguration.class));

  @ParameterizedTest
  @ValueSource(strings = {"24h", "0"})
  void an_application_that_sets_the_removed_ttl_does_not_start(String ttl) {
    contextRunner
        .withPropertyValues("substrate.dynamodb.journal.ttl=" + ttl)
        .run(context ->
            assertThat(context)
                .getFailure()
                .rootCause()
                .isInstanceOf(InvalidConfigurationPropertyValueException.class)
                .hasMessageContaining("substrate.dynamodb.journal.ttl")
                .hasMessageContaining("the TTLs that the application gives them"));
  }

  @Test
  void an_application_without_dynamodb_journals_still_starts() {
    contextRunner
        .withPropertyValues(
            "substrate.dynamodb.journal.enabled=false", "substrate.dynamodb.journal.ttl=1h")
        .run(context -> assertThat(context).hasNotFailed());
  }

  @Test
  void the_table_has_a_name_that_earlier_versions_did_not_use() {
    answer(denied());

    contextRunner.run(context ->
        assertThat(context.getBean(DynamoDbProperties.class).journal().tableName())
            .isEqualTo("substrate_journals"));
  }

  @Test
  void an_application_that_may_not_describe_the_table_starts_with_a_warning(CapturedOutput output) {
    answer(denied());

    contextRunner.run(context -> assertThat(context).hasSingleBean(DynamoDbJournalSpi.class));

    assertThat(output).contains("WARN", "substrate_journals", "dynamodb:DescribeTable");
    verify(client, never()).createTable(any(CreateTableRequest.class));
  }

  @Test
  void an_application_that_creates_its_table_itself_starts_without_dynamodb(CapturedOutput output) {
    answer(SdkClientException.create("no connection"));

    contextRunner
        .withPropertyValues(NO_TABLES)
        .run(context -> assertThat(context).hasSingleBean(DynamoDbJournalSpi.class));

    assertThat(output).contains("WARN", "substrate_journals", "no connection");
  }

  @Test
  void an_application_whose_table_is_missing_does_not_start() {
    answer(ResourceNotFoundException.builder().message("none").build());

    contextRunner
        .withPropertyValues(NO_TABLES)
        .run(context ->
            assertThat(context)
                .getFailure()
                .rootCause()
                .hasMessageContaining("substrate_journals")
                .hasMessageContaining("doesn't exist"));
    verify(client, never()).createTable(any(CreateTableRequest.class));
  }

  @Test
  void an_application_that_may_not_create_its_missing_table_does_not_start() {
    answer(ResourceNotFoundException.builder().message("none").build());
    when(client.createTable(any(CreateTableRequest.class))).thenThrow(denied());

    contextRunner.run(context ->
        assertThat(context)
            .getFailure()
            .hasStackTraceContaining("substrate_journals")
            .hasStackTraceContaining("dynamodb:CreateTable"));
  }

  private void answer(RuntimeException failure) {
    when(client.describeTable(any(DescribeTableRequest.class))).thenThrow(failure);
  }

  private static RuntimeException denied() {
    return DynamoDbException.builder()
        .awsErrorDetails(AwsErrorDetails.builder().errorCode("AccessDeniedException").build())
        .message("denied")
        .build();
  }
}
