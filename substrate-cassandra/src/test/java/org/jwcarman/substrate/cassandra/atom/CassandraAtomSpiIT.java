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
package org.jwcarman.substrate.cassandra.atom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import com.datastax.oss.driver.api.core.ConsistencyLevel;
import com.datastax.oss.driver.api.core.CqlIdentifier;
import com.datastax.oss.driver.api.core.CqlSession;
import com.datastax.oss.driver.api.core.cql.BoundStatement;
import com.datastax.oss.driver.api.core.cql.Statement;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.atom.AtomAlreadyExistsException;
import org.jwcarman.substrate.cassandra.CassandraAutoConfiguration;
import org.jwcarman.substrate.cassandra.CassandraTestContainer;
import org.jwcarman.substrate.core.atom.CasResult;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.support.AbstractBeanDefinition;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class CassandraAtomSpiIT {

  private static CqlSession session;
  private static CassandraAtomSpi atom;

  @BeforeAll
  static void openSession() {
    session =
        CqlSession.builder()
            .addContactPoint(
                new InetSocketAddress(
                    CassandraTestContainer.INSTANCE.getHost(),
                    CassandraTestContainer.INSTANCE.getMappedPort(9042)))
            .withLocalDatacenter("datacenter1")
            .withKeyspace(CqlIdentifier.fromCql("substrate_test"))
            .build();
    atom = new CassandraAtomSpi(session, "substrate:atom:", "substrate_atoms", false);
  }

  @AfterAll
  static void closeSession() {
    if (session != null) {
      session.close();
    }
  }

  @BeforeEach
  void truncate() {
    session.execute("TRUNCATE substrate_atoms");
  }

  @Test
  void existsReturnsFalseForNeverCreatedKey() {
    assertThat(atom.exists(atom.atomKey("never"))).isFalse();
  }

  @Test
  void existsReturnsTrueAfterCreate() {
    String key = atom.atomKey("exists-test");
    atom.create(key, "v".getBytes(StandardCharsets.UTF_8), "tok", Duration.ofMinutes(5));
    assertThat(atom.exists(key)).isTrue();
  }

  @Test
  void createAndRead() {
    String key = atom.atomKey("test1");
    atom.create(key, "hello".getBytes(StandardCharsets.UTF_8), "tok1", Duration.ofMinutes(5));

    var result = atom.read(key);

    assertThat(result).isPresent();
    assertThat(new String(result.get().value(), StandardCharsets.UTF_8)).isEqualTo("hello");
    assertThat(result.get().token()).isEqualTo("tok1");
  }

  @Test
  void createThrowsOnDuplicate() {
    String key = atom.atomKey("dup");
    atom.create(key, "first".getBytes(StandardCharsets.UTF_8), "tok1", Duration.ofMinutes(5));

    byte[] value = "second".getBytes(StandardCharsets.UTF_8);
    Duration ttl = Duration.ofMinutes(5);
    assertThatThrownBy(() -> atom.create(key, value, "tok2", ttl))
        .isInstanceOf(AtomAlreadyExistsException.class);
  }

  @Test
  void concurrentCreateExactlyOneWins() throws InterruptedException {
    String key = atom.atomKey("race");
    int threads = 5;
    CountDownLatch latch = new CountDownLatch(1);
    AtomicInteger successes = new AtomicInteger();
    AtomicInteger failures = new AtomicInteger();

    try (ExecutorService executor = Executors.newFixedThreadPool(threads)) {
      for (int i = 0; i < threads; i++) {
        int idx = i;
        executor.submit(() -> {
          try {
            latch.await();
            atom.create(
                key,
                ("val" + idx).getBytes(StandardCharsets.UTF_8),
                "tok" + idx,
                Duration.ofMinutes(5));
            successes.incrementAndGet();
          } catch (AtomAlreadyExistsException _) {
            failures.incrementAndGet();
          } catch (InterruptedException _) {
            Thread.currentThread().interrupt();
          }
        });
      }
      latch.countDown();
      executor.shutdown();
      executor.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS);
    }

    assertThat(successes.get()).isEqualTo(1);
    assertThat(failures.get()).isEqualTo(threads - 1);
  }

  @Test
  void readReturnsEmptyForAbsentKey() {
    assertThat(atom.read(atom.atomKey("nonexistent"))).isEmpty();
  }

  @Test
  void setUpdatesExistingAtom() {
    String key = atom.atomKey("settest");
    atom.create(key, "original".getBytes(StandardCharsets.UTF_8), "tok1", Duration.ofMinutes(5));

    boolean applied =
        atom.set(key, "updated".getBytes(StandardCharsets.UTF_8), "tok2", Duration.ofMinutes(5));

    assertThat(applied).isTrue();
    var result = atom.read(key);
    assertThat(result).isPresent();
    assertThat(new String(result.get().value(), StandardCharsets.UTF_8)).isEqualTo("updated");
    assertThat(result.get().token()).isEqualTo("tok2");
  }

  @Test
  void setReturnsFalseForAbsentKey() {
    boolean applied =
        atom.set(
            atom.atomKey("missing"),
            "val".getBytes(StandardCharsets.UTF_8),
            "tok",
            Duration.ofMinutes(5));

    assertThat(applied).isFalse();
  }

  @Test
  void touchExtendsExistingAtom() {
    String key = atom.atomKey("touchtest");
    atom.create(key, "data".getBytes(StandardCharsets.UTF_8), "tok1", Duration.ofMinutes(5));

    boolean applied = atom.touch(key, Duration.ofMinutes(10));

    assertThat(applied).isTrue();
    assertThat(atom.read(key)).isPresent();
  }

  @Test
  void touchReturnsFalseForAbsentKey() {
    assertThat(atom.touch(atom.atomKey("missing"), Duration.ofMinutes(5))).isFalse();
  }

  @Test
  void deleteRemovesAtom() {
    String key = atom.atomKey("deltest");
    atom.create(key, "data".getBytes(StandardCharsets.UTF_8), "tok1", Duration.ofMinutes(5));

    atom.delete(key);

    assertThat(atom.read(key)).isEmpty();
  }

  @Test
  void deleteIsIdempotent() {
    String key = atom.atomKey("deltwice");
    atom.create(key, "data".getBytes(StandardCharsets.UTF_8), "tok1", Duration.ofMinutes(5));

    atom.delete(key);
    atom.delete(key);

    assertThat(atom.read(key)).isEmpty();
  }

  @Test
  void ttlExpiryMakesAtomDisappear() {
    String key = atom.atomKey("ttltest");
    atom.create(key, "ephemeral".getBytes(StandardCharsets.UTF_8), "tok1", Duration.ofSeconds(2));

    assertThat(atom.read(key)).isPresent();

    await()
        .atMost(Duration.ofSeconds(10))
        .pollInterval(Duration.ofMillis(500))
        .untilAsserted(() -> assertThat(atom.read(key)).isEmpty());
  }

  @Test
  void setReturnsFalseAfterTtlExpiry() {
    String key = atom.atomKey("ttlset");
    atom.create(key, "data".getBytes(StandardCharsets.UTF_8), "tok1", Duration.ofSeconds(2));

    await()
        .atMost(Duration.ofSeconds(10))
        .pollInterval(Duration.ofMillis(500))
        .untilAsserted(() -> assertThat(atom.read(key)).isEmpty());

    assertThat(atom.set(key, "new".getBytes(StandardCharsets.UTF_8), "tok2", Duration.ofMinutes(5)))
        .isFalse();
  }

  @Test
  void touchReturnsFalseAfterTtlExpiry() {
    String key = atom.atomKey("ttltouch");
    atom.create(key, "data".getBytes(StandardCharsets.UTF_8), "tok1", Duration.ofSeconds(2));

    await()
        .atMost(Duration.ofSeconds(10))
        .pollInterval(Duration.ofMillis(500))
        .untilAsserted(() -> assertThat(atom.read(key)).isEmpty());

    assertThat(atom.touch(key, Duration.ofMinutes(5))).isFalse();
  }

  @Test
  void atomKeyUsesConfiguredPrefix() {
    assertThat(atom.atomKey("my-atom")).isEqualTo("substrate:atom:my-atom");
  }

  @Test
  void compareAndSetCommitsWhenTokenMatches() {
    String key = atom.atomKey("cas-match-" + System.nanoTime());
    atom.create(key, "v1".getBytes(StandardCharsets.UTF_8), "tok-1", Duration.ofMinutes(5));

    CasResult result =
        atom.compareAndSet(
            key, "tok-1", "v2".getBytes(StandardCharsets.UTF_8), "tok-2", Duration.ofMinutes(5));

    assertThat(result).isEqualTo(CasResult.COMMITTED);
    assertThat(atom.read(key))
        .hasValueSatisfying(raw -> {
          assertThat(raw.value()).isEqualTo("v2".getBytes(StandardCharsets.UTF_8));
          assertThat(raw.token()).isEqualTo("tok-2");
        });
  }

  @Test
  void compareAndSetReportsAbsentForExpiredAtom() {
    String key = atom.atomKey("cas-expired-" + System.nanoTime());
    atom.create(key, "v1".getBytes(StandardCharsets.UTF_8), "tok-1", Duration.ofSeconds(2));

    // Poll read() rather than compareAndSet(): a committed CAS would refresh the TTL.
    await()
        .atMost(Duration.ofSeconds(10))
        .pollInterval(Duration.ofMillis(500))
        .untilAsserted(() -> assertThat(atom.read(key)).isEmpty());

    assertThat(
            atom.compareAndSet(
                key,
                "tok-1",
                "v2".getBytes(StandardCharsets.UTF_8),
                "tok-2",
                Duration.ofMinutes(5)))
        .isEqualTo(CasResult.ABSENT);
  }

  @Test
  void compareAndSetReportsMismatchAndLeavesValueUntouched() {
    String key = atom.atomKey("cas-mismatch-" + System.nanoTime());
    atom.create(key, "v1".getBytes(StandardCharsets.UTF_8), "tok-1", Duration.ofMinutes(5));

    CasResult result =
        atom.compareAndSet(
            key, "stale", "v2".getBytes(StandardCharsets.UTF_8), "tok-2", Duration.ofMinutes(5));

    assertThat(result).isEqualTo(CasResult.TOKEN_MISMATCH);
    assertThat(atom.read(key))
        .hasValueSatisfying(raw -> {
          assertThat(raw.value()).isEqualTo("v1".getBytes(StandardCharsets.UTF_8));
          assertThat(raw.token()).isEqualTo("tok-1");
        });
  }

  @Test
  void compareAndSetReportsAbsentForDeletedAtom() {
    String key = atom.atomKey("cas-deleted-" + System.nanoTime());
    atom.create(key, "v1".getBytes(StandardCharsets.UTF_8), "tok-1", Duration.ofMinutes(5));
    atom.delete(key);

    assertThat(
            atom.compareAndSet(
                key,
                "tok-1",
                "v2".getBytes(StandardCharsets.UTF_8),
                "tok-2",
                Duration.ofMinutes(5)))
        .isEqualTo(CasResult.ABSENT);
  }

  @Test
  void compareAndSetReportsAbsentForNeverCreatedAtom() {
    String key = atom.atomKey("cas-missing-" + System.nanoTime());

    assertThat(
            atom.compareAndSet(
                key,
                "tok-1",
                "v2".getBytes(StandardCharsets.UTF_8),
                "tok-2",
                Duration.ofMinutes(5)))
        .isEqualTo(CasResult.ABSENT);
  }

  @Test
  void sweepReturnsZero() {
    assertThat(atom.sweep(100)).isZero();
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class What_is_asked_of_Cassandra {

    private List<Statement<?>> useEverything(CqlSession real) {
      CqlSession watched = mock(CqlSession.class, delegatesTo(real));
      CassandraAtomSpi spi = new CassandraAtomSpi(watched, "", "substrate_atoms", false);
      Duration ttl = Duration.ofMinutes(5);
      spi.create("used", new byte[] {1}, "tok1", ttl);
      spi.read("used");
      spi.exists("used");
      spi.set("used", new byte[] {2}, "tok2", ttl);
      spi.compareAndSet("used", "tok2", new byte[] {3}, "tok3", ttl);
      spi.touch("used", ttl);
      spi.delete("used");
      ArgumentCaptor<BoundStatement> statements = ArgumentCaptor.forClass(BoundStatement.class);
      verify(watched, atLeast(1)).execute(statements.capture());
      return List.copyOf(statements.getAllValues());
    }

    /** With less, a read can miss what was written just before. */
    @Test
    void everything_uses_a_quorum() {
      assertThat(useEverything(session))
          .hasSize(8)
          .allSatisfy(statement -> {
            assertThat(statement.getConsistencyLevel()).isEqualTo(ConsistencyLevel.QUORUM);
            assertThat(statement.getSerialConsistencyLevel()).isEqualTo(ConsistencyLevel.SERIAL);
          });
    }

    @Test
    void one_data_center_is_enough_if_the_driver_says_so() {
      try (CqlSession local = CassandraTestContainer.session("LOCAL_SERIAL")) {
        assertThat(useEverything(local))
            .hasSize(8)
            .allSatisfy(statement -> {
              assertThat(statement.getConsistencyLevel()).isEqualTo(ConsistencyLevel.LOCAL_QUORUM);
              assertThat(statement.getSerialConsistencyLevel())
                  .isEqualTo(ConsistencyLevel.LOCAL_SERIAL);
            });
      }
    }

    /** The answer to a repeated change would be that it wasn't made. */
    @Test
    void the_driver_repeats_reads_but_not_changes() {
      assertThat(useEverything(session))
          .extracting(Statement::isIdempotent)
          .containsExactly(false, true, true, false, false, true, false, false);
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class When_an_application_starts_without_the_table {

    private static final String TABLE = "atoms_of_a_new_application";

    private final ApplicationContextRunner application =
        new ApplicationContextRunner()
            .withConfiguration(
                AutoConfigurations.of(
                    CassandraAutoConfiguration.class, CassandraAtomAutoConfiguration.class))
            .withBean(
                CqlSession.class,
                () -> session,
                definition -> ((AbstractBeanDefinition) definition).setDestroyMethodName(""))
            .withPropertyValues("substrate.cassandra.atom.table-name=" + TABLE);

    @BeforeEach
    void dropTable() {
      session.execute("DROP TABLE IF EXISTS " + TABLE);
    }

    @Test
    void the_table_is_created() {
      application.run(context -> {
        CassandraAtomSpi spi = context.getBean(CassandraAtomSpi.class);
        spi.create("first", new byte[] {1}, "tok1", Duration.ofMinutes(5));
        assertThat(spi.read("first")).isPresent();
      });
    }

    @Test
    void the_next_start_keeps_the_table() {
      application.run(context ->
          context
              .getBean(CassandraAtomSpi.class)
              .create("kept", new byte[] {1}, "tok1", Duration.ofMinutes(5)));

      application.run(
          context -> assertThat(context.getBean(CassandraAtomSpi.class).read("kept")).isPresent());
    }

    @Test
    void it_does_not_start_if_the_application_creates_the_table_itself() {
      application
          .withPropertyValues(
              "substrate.cassandra.atom.auto-create-schema=false",
              // The driver would still have the statements of the other tests' table.
              "substrate.cassandra.atom.table-name=never_created")
          .run(
              context -> assertThat(context).getFailure().hasStackTraceContaining("never_created"));
    }
  }
}
