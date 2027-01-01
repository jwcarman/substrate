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
package org.jwcarman.substrate.mongodb.journal;

import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import java.time.Duration;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.springframework.dao.DataAccessException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.testcontainers.mongodb.MongoDBContainer;

@DisplayNameGeneration(ReplaceUnderscores.class)
class MongoDbJournalStoppedIT {

  private static final Duration LONG = Duration.ofMinutes(10);

  @ParameterizedTest
  @ValueSource(
      strings = {
        "create",
        "find",
        "append",
        "readAfter",
        "readLast",
        "complete",
        "isComplete",
        "delete",
        "sweep"
      })
  void a_stopped_server_is_an_error(String operation) {
    assertThatExceptionOfType(DataAccessException.class).isThrownBy(Stopped.operation(operation));
  }

  private static final class Stopped {

    private static final JournalRef JOURNAL;
    private static final MongoDbJournalSpi SPI;

    static {
      try (MongoDBContainer server = new MongoDBContainer("mongo:7")) {
        server.start();
        MongoClient client =
            MongoClients.create(
                server.getConnectionString()
                    + "/?serverSelectionTimeoutMS=500&connectTimeoutMS=500");
        SPI = new MongoDbJournalSpi(new MongoTemplate(client, "stopped"), "stopped:", "journals");
        JOURNAL = SPI.create("stopped:journal", LONG);
      }
    }

    static ThrowingCallable operation(String name) {
      return switch (name) {
        case "create" -> () -> SPI.create("stopped:other", LONG);
        case "find" -> () -> SPI.find(JOURNAL.key());
        case "append" -> () -> SPI.append(JOURNAL, new byte[1], LONG);
        case "readAfter" -> () -> SPI.readAfter(JOURNAL, "0");
        case "readLast" -> () -> SPI.readLast(JOURNAL, 1);
        case "complete" -> () -> SPI.complete(JOURNAL, LONG);
        case "isComplete" -> () -> SPI.isComplete(JOURNAL);
        case "delete" -> () -> SPI.delete(JOURNAL);
        case "sweep" -> () -> SPI.sweep(1);
        default -> throw new IllegalArgumentException(name);
      };
    }
  }
}
