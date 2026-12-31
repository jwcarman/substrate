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
package org.jwcarman.substrate.postgresql.notifier;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import com.zaxxer.hikari.HikariDataSource;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.postgresql.PostgresTestContainer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

class PostgresNotifierSpiIT {

  private DataSource dataSource;
  private PostgresNotifierSpi notifier;

  @BeforeEach
  void setUp() {
    dataSource = createDataSource();
    JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);
    notifier = new PostgresNotifierSpi(jdbcTemplate, dataSource, "substrate_notify");
    notifier.start();
    await().atMost(Duration.ofSeconds(5)).until(notifier::isListening);
  }

  @AfterEach
  void tearDown() {
    if (notifier != null && notifier.isRunning()) {
      notifier.stop();
    }
  }

  @Test
  void publishAndSubscribeFullLifecycle() {
    List<byte[]> received = new CopyOnWriteArrayList<>();
    notifier.subscribe(received::add);

    byte[] payload = "test-payload".getBytes(UTF_8);
    notifier.notify(payload);

    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> {
          assertThat(received).hasSize(1);
          assertThat(received.get(0)).isEqualTo(payload);
        });
  }

  @Test
  void multipleNotificationsAreDelivered() {
    List<byte[]> received = new CopyOnWriteArrayList<>();
    notifier.subscribe(received::add);

    byte[] p1 = "payload-1".getBytes(UTF_8);
    byte[] p2 = "payload-2".getBytes(UTF_8);
    byte[] p3 = "payload-3".getBytes(UTF_8);
    notifier.notify(p1);
    notifier.notify(p2);
    notifier.notify(p3);

    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(received).containsExactly(p1, p2, p3));
  }

  @Test
  void multipleHandlersReceiveNotifications() {
    List<byte[]> handler1 = new CopyOnWriteArrayList<>();
    List<byte[]> handler2 = new CopyOnWriteArrayList<>();

    notifier.subscribe(handler1::add);
    notifier.subscribe(handler2::add);

    byte[] payload = "value".getBytes(UTF_8);
    notifier.notify(payload);

    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> {
          assertThat(handler1).containsExactly(payload);
          assertThat(handler2).containsExactly(payload);
        });
  }

  @Test
  void invalidChannelNameThrowsException() {
    JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);
    assertThatThrownBy(() -> new PostgresNotifierSpi(jdbcTemplate, dataSource, "invalid:channel"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Invalid PostgreSQL channel name");
  }

  @Test
  void startAndStopAreIdempotent() {
    assertThat(notifier.isRunning()).isTrue();
    notifier.stop();
    assertThat(notifier.isRunning()).isFalse();
    notifier.stop();
    assertThat(notifier.isRunning()).isFalse();
  }

  @Test
  void reconnectsAfterConnectionLoss() throws Exception {
    List<byte[]> received = new CopyOnWriteArrayList<>();
    notifier.subscribe(received::add);

    // Send a notification before the connection drop to verify baseline
    byte[] before = "before".getBytes(UTF_8);
    notifier.notify(before);
    await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(received).hasSize(1));

    // Close the listener's dedicated connection to simulate connection loss
    notifier.listenConnection.get().close();

    // Wait for the listener to detect the loss and reconnect
    await().atMost(Duration.ofSeconds(10)).until(() -> !notifier.isListening());
    await().atMost(Duration.ofSeconds(10)).until(notifier::isListening);

    // Send a notification after reconnection
    byte[] after = "after".getBytes(UTF_8);
    notifier.notify(after);
    await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(received).hasSizeGreaterThanOrEqualTo(2));
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class In_a_transaction_that_rolls_back {

    private final List<String> received = new CopyOnWriteArrayList<>();

    @BeforeEach
    void listen() {
      notifier.subscribe(payload -> received.add(new String(payload, UTF_8)));
    }

    @Test
    void what_is_sent_at_once_arrives_before_the_end() {
      inTransaction()
          .executeWithoutResult(status -> {
            status.setRollbackOnly();
            notifier.notifyAtOnce("stored".getBytes(UTF_8));
            await().atMost(Duration.ofSeconds(5)).until(() -> received.size() == 1);
          });

      assertThat(received).containsExactly("stored");
    }

    @Test
    void other_notices_are_rolled_back_too() {
      inTransaction()
          .executeWithoutResult(status -> {
            status.setRollbackOnly();
            notifier.notify("undone".getBytes(UTF_8));
          });
      notifier.notify("later".getBytes(UTF_8));

      await().atMost(Duration.ofSeconds(5)).until(() -> !received.isEmpty());
      assertThat(received).containsExactly("later");
    }

    private TransactionTemplate inTransaction() {
      return new TransactionTemplate(new JdbcTransactionManager(dataSource));
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class Without_a_connection {

    @Test
    void a_notice_about_something_stored_is_dropped() {
      HikariDataSource closed = PostgresTestContainer.pool();
      var unconnected =
          new PostgresNotifierSpi(new JdbcTemplate(closed), closed, "substrate_notify");
      closed.close();
      byte[] payload = "stored".getBytes(UTF_8);

      assertThatCode(() -> unconnected.notifyAtOnce(payload)).doesNotThrowAnyException();
    }
  }

  private DataSource createDataSource() {
    DriverManagerDataSource ds = new DriverManagerDataSource();
    ds.setUrl(PostgresTestContainer.INSTANCE.getJdbcUrl());
    ds.setUsername(PostgresTestContainer.INSTANCE.getUsername());
    ds.setPassword(PostgresTestContainer.INSTANCE.getPassword());
    return ds;
  }
}
