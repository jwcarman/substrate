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
package org.jwcarman.substrate.core.autoconfigure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

import java.time.Duration;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.jwcarman.codec.autoconfigure.JacksonCodecAutoConfiguration;
import org.jwcarman.substrate.BlockingSubscription;
import org.jwcarman.substrate.NextResult;
import org.jwcarman.substrate.atom.AtomFactory;
import org.jwcarman.substrate.atom.Snapshot;
import org.jwcarman.substrate.core.atom.AtomSpi;
import org.jwcarman.substrate.core.journal.JournalSpi;
import org.jwcarman.substrate.core.mailbox.MailboxSpi;
import org.jwcarman.substrate.core.memory.atom.InMemoryAtomSpi;
import org.jwcarman.substrate.core.memory.journal.InMemoryJournalSpi;
import org.jwcarman.substrate.core.memory.mailbox.InMemoryMailboxSpi;
import org.jwcarman.substrate.journal.JournalEntry;
import org.jwcarman.substrate.journal.JournalFactory;
import org.jwcarman.substrate.mailbox.MailboxFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.json.JsonMapper;

@DisplayNameGeneration(ReplaceUnderscores.class)
class PollIntervalAutoConfigurationTest {

  private static final Duration TTL = Duration.ofMinutes(5);

  /** At the default of one second, five seconds hold no more than six reads. */
  private static final long PATIENCE_MILLIS = 5_000;

  private static final int MORE_READS_THAN_THE_DEFAULT_ALLOWS = 20;

  private final ApplicationContextRunner contextRunner =
      new ApplicationContextRunner()
          .withConfiguration(
              AutoConfigurations.of(
                  JacksonCodecAutoConfiguration.class, SubstrateAutoConfiguration.class))
          .withUserConfiguration(SpiedBackends.class);

  @Configuration
  static class SpiedBackends {

    @Bean
    JsonMapper jsonMapper() {
      return JsonMapper.builder().build();
    }

    @Bean
    AtomSpi atomSpi() {
      return spy(new InMemoryAtomSpi());
    }

    @Bean
    JournalSpi journalSpi() {
      return spy(new InMemoryJournalSpi());
    }

    @Bean
    MailboxSpi mailboxSpi() {
      return spy(new InMemoryMailboxSpi());
    }
  }

  @Nested
  class An_idle_subscription_reads_as_often_as_configured {

    @Test
    void on_an_atom() {
      contextRunner
          .withPropertyValues("substrate.atom.subscription.poll-interval=10ms")
          .run(context -> {
            var atom =
                context.getBean(AtomFactory.class).create("idle", String.class, "value", TTL);
            try (BlockingSubscription<Snapshot<String>> _ = atom.subscribe()) {
              verify(
                      context.getBean(AtomSpi.class),
                      timeout(PATIENCE_MILLIS).atLeast(MORE_READS_THAN_THE_DEFAULT_ALLOWS))
                  .read(any());
            }
          });
    }

    @Test
    void on_a_journal() {
      contextRunner
          .withPropertyValues("substrate.journal.subscription.poll-interval=10ms")
          .run(context -> {
            var journal = context.getBean(JournalFactory.class).create("idle", String.class, TTL);
            try (BlockingSubscription<JournalEntry<String>> _ = journal.subscribe()) {
              verify(
                      context.getBean(JournalSpi.class),
                      timeout(PATIENCE_MILLIS).atLeast(MORE_READS_THAN_THE_DEFAULT_ALLOWS))
                  .isComplete(any());
            }
          });
    }

    @Test
    void on_a_mailbox() {
      contextRunner
          .withPropertyValues("substrate.mailbox.subscription.poll-interval=10ms")
          .run(context -> {
            var mailbox = context.getBean(MailboxFactory.class).create("idle", String.class, TTL);
            try (BlockingSubscription<String> _ = mailbox.subscribe()) {
              verify(
                      context.getBean(MailboxSpi.class),
                      timeout(PATIENCE_MILLIS).atLeast(MORE_READS_THAN_THE_DEFAULT_ALLOWS))
                  .get(any());
            }
          });
    }
  }

  @Nested
  class An_interval_that_is_not_positive {

    @ParameterizedTest
    @ValueSource(
        strings = {
          "substrate.atom.subscription.poll-interval=0s",
          "substrate.journal.subscription.poll-interval=0s",
          "substrate.mailbox.subscription.poll-interval=0s",
          "substrate.mailbox.subscription.poll-interval=-1s"
        })
    void stops_the_application_from_starting(String property) {
      contextRunner
          .withPropertyValues(property)
          .run(context ->
              assertThat(context)
                  .getFailure()
                  .rootCause()
                  .isInstanceOf(IllegalArgumentException.class)
                  .hasMessageContaining("pollInterval must be positive"));
    }
  }

  @Nested
  class The_time_until_a_failing_backend_is_reported {

    @Test
    void is_as_configured_for_a_journal() {
      var cause = new IllegalStateException("down");
      contextRunner
          .withPropertyValues("substrate.subscription.error-after=0s")
          .run(context -> {
            var journal = context.getBean(JournalFactory.class).create("down", String.class, TTL);
            doThrow(cause).when(context.getBean(JournalSpi.class)).readAfter(any(), any());

            var subscription = journal.subscribeAfter("0-0");

            assertThat(subscription.next(Duration.ofSeconds(5)))
                .isEqualTo(new NextResult.Errored<>(cause));
          });
    }

    @Test
    void is_as_configured_for_an_atom() {
      var cause = new IllegalStateException("down");
      contextRunner
          .withPropertyValues("substrate.subscription.error-after=0s")
          .run(context -> {
            var atom =
                context.getBean(AtomFactory.class).create("down", String.class, "value", TTL);
            doThrow(cause).when(context.getBean(AtomSpi.class)).read(any());

            var subscription = atom.subscribe();

            assertThat(subscription.next(Duration.ofSeconds(5)))
                .isEqualTo(new NextResult.Errored<>(cause));
          });
    }

    @Test
    void is_as_configured_for_a_mailbox() {
      var cause = new IllegalStateException("down");
      contextRunner
          .withPropertyValues("substrate.subscription.error-after=0s")
          .run(context -> {
            var mailbox = context.getBean(MailboxFactory.class).create("down", String.class, TTL);
            doThrow(cause).when(context.getBean(MailboxSpi.class)).get(any());

            var subscription = mailbox.subscribe();

            assertThat(subscription.next(Duration.ofSeconds(5)))
                .isEqualTo(new NextResult.Errored<>(cause));
          });
    }

    @Test
    void must_not_be_negative() {
      contextRunner
          .withPropertyValues("substrate.subscription.error-after=-1s")
          .run(context ->
              assertThat(context)
                  .getFailure()
                  .rootCause()
                  .isInstanceOf(IllegalArgumentException.class)
                  .hasMessageContaining("errorAfter must not be negative"));
    }
  }
}
