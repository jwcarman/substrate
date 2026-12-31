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
package org.jwcarman.substrate.postgresql;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.zaxxer.hikari.HikariDataSource;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.jwcarman.substrate.core.atom.CasResult;
import org.jwcarman.substrate.core.atom.RawAtom;
import org.jwcarman.substrate.postgresql.atom.PostgresAtomSpi;
import org.jwcarman.substrate.postgresql.mailbox.PostgresMailboxSpi;
import org.jwcarman.substrate.postgresql.notifier.PostgresNotifierSpi;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Writes through a pool whose connections don't commit by themselves, as others see them. */
@DisplayNameGeneration(ReplaceUnderscores.class)
class PostgresWithoutAutoCommitIT {

  private static final Duration LONG = Duration.ofHours(1);
  private static final String KEY = "manual:key";

  private final HikariDataSource pool = PostgresTestContainer.pool();
  private final HikariDataSource othersPool = PostgresTestContainer.pool();
  private final JdbcTemplate others = new JdbcTemplate(othersPool);

  @BeforeEach
  void setUp() {
    pool.setAutoCommit(false);
    PostgresTestSchema.create(othersPool);
    others.update("DELETE FROM substrate_atom");
    others.update("DELETE FROM substrate_mailbox");
  }

  @AfterEach
  void tearDown() {
    pool.close();
    othersPool.close();
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class An_atom {

    private final PostgresAtomSpi atoms = new PostgresAtomSpi(new JdbcTemplate(pool), "manual:");
    private final PostgresAtomSpi seen = new PostgresAtomSpi(others, "manual:");

    @Test
    void is_created() {
      atoms.create(KEY, new byte[] {1}, "one", LONG);

      assertThat(seen.read(KEY)).map(RawAtom::token).contains("one");
    }

    @Test
    void is_set() {
      seen.create(KEY, new byte[] {1}, "one", LONG);

      assertThat(atoms.set(KEY, new byte[] {2}, "two", LONG)).isTrue();

      assertThat(seen.read(KEY)).map(RawAtom::token).contains("two");
    }

    @Test
    void is_compared_and_set() {
      seen.create(KEY, new byte[] {1}, "one", LONG);

      assertThat(atoms.compareAndSet(KEY, "one", new byte[] {2}, "two", LONG))
          .isEqualTo(CasResult.COMMITTED);

      assertThat(seen.read(KEY)).map(RawAtom::token).contains("two");
    }

    @Test
    void is_touched() {
      seen.create(KEY, new byte[] {1}, "one", LONG);

      assertThat(atoms.touch(KEY, LONG.multipliedBy(5))).isTrue();

      assertThat(
              others.queryForObject(
                  "SELECT expires_at > NOW() + INTERVAL '2 hours' FROM substrate_atom",
                  Boolean.class))
          .isTrue();
    }

    @Test
    void is_deleted() {
      seen.create(KEY, new byte[] {1}, "one", LONG);

      atoms.delete(KEY);

      assertThat(seen.exists(KEY)).isFalse();
    }

    @Test
    void is_swept() {
      seen.create(KEY, new byte[] {1}, "one", LONG.negated());

      assertThat(atoms.sweep(10)).isEqualTo(1);

      assertThat(rowsOf("substrate_atom")).isZero();
    }

    @Test
    void takes_part_in_the_callers_transaction() {
      inTransaction()
          .executeWithoutResult(status -> {
            atoms.create(KEY, new byte[] {1}, "one", LONG);
            status.setRollbackOnly();
          });

      assertThat(seen.exists(KEY)).isFalse();
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class A_mailbox {

    private final PostgresMailboxSpi mailboxes =
        new PostgresMailboxSpi(new JdbcTemplate(pool), "manual:");
    private final PostgresMailboxSpi seen = new PostgresMailboxSpi(others, "manual:");

    @Test
    void is_created() {
      mailboxes.create(KEY, LONG);

      assertThat(seen.exists(KEY)).isTrue();
    }

    @Test
    void is_delivered_to() {
      seen.create(KEY, LONG);

      mailboxes.deliver(KEY, new byte[] {1});

      assertThat(seen.get(KEY)).contains(new byte[] {1});
    }

    @Test
    void is_deleted() {
      seen.create(KEY, LONG);

      mailboxes.delete(KEY);

      assertThat(seen.exists(KEY)).isFalse();
    }

    @Test
    void is_swept() {
      seen.create(KEY, LONG.negated());

      assertThat(mailboxes.sweep(10)).isEqualTo(1);

      assertThat(rowsOf("substrate_mailbox")).isZero();
    }

    @Test
    void takes_part_in_the_callers_transaction() {
      inTransaction()
          .executeWithoutResult(status -> {
            mailboxes.create(KEY, LONG);
            status.setRollbackOnly();
          });

      assertThat(seen.exists(KEY)).isFalse();
    }
  }

  @Nested
  @DisplayNameGeneration(ReplaceUnderscores.class)
  class A_notification {

    private final PostgresNotifierSpi notifier =
        new PostgresNotifierSpi(new JdbcTemplate(pool), pool, "manual_commit");
    private final List<byte[]> received = new CopyOnWriteArrayList<>();

    @BeforeEach
    void listen() {
      notifier.subscribe(received::add);
      notifier.start();
      await().until(notifier::isListening);
    }

    @AfterEach
    void stop() {
      notifier.stop();
    }

    @Test
    void is_sent() {
      notifier.notify(new byte[] {1});

      await().atMost(Duration.ofSeconds(5)).until(() -> received.size() == 1);
    }

    @Test
    void waits_for_the_callers_transaction() {
      inTransaction()
          .executeWithoutResult(status -> {
            notifier.notify(new byte[] {1});
            status.setRollbackOnly();
          });
      inTransaction().executeWithoutResult(_ -> notifier.notify(new byte[] {2}));

      await().atMost(Duration.ofSeconds(5)).until(() -> !received.isEmpty());
      assertThat(received).containsExactly(new byte[] {2});
    }
  }

  private TransactionTemplate inTransaction() {
    return new TransactionTemplate(new JdbcTransactionManager(pool));
  }

  private int rowsOf(String table) {
    return others.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
  }
}
