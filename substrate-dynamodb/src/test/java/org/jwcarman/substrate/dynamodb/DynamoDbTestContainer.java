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

import java.util.List;
import org.testcontainers.localstack.LocalStackContainer;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;

public final class DynamoDbTestContainer {

  public static final LocalStackContainer INSTANCE =
      new LocalStackContainer(DockerImageName.parse("localstack/localstack:3.8"))
          .withServices("dynamodb")
          // LocalStack sometimes fails to start on a busy machine.
          .withStartupAttempts(3);

  static {
    INSTANCE.start();
  }

  private DynamoDbTestContainer() {}

  public static DynamoDbClient client(ExecutionInterceptor... interceptors) {
    return DynamoDbClient.builder()
        .endpointOverride(INSTANCE.getEndpoint())
        .credentialsProvider(
            StaticCredentialsProvider.create(
                AwsBasicCredentials.create(INSTANCE.getAccessKey(), INSTANCE.getSecretKey())))
        .region(Region.of(INSTANCE.getRegion()))
        .overrideConfiguration(override -> override.executionInterceptors(List.of(interceptors)))
        .build();
  }
}
