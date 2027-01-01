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
package org.jwcarman.substrate.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;
import org.jwcarman.codec.jackson.JacksonCodecFactory;
import org.jwcarman.substrate.BlockingSubscription;
import org.jwcarman.substrate.NextResult;
import org.jwcarman.substrate.core.journal.DefaultJournalFactory;
import org.jwcarman.substrate.core.journal.JournalLimits;
import org.jwcarman.substrate.core.journal.JournalSpi;
import org.jwcarman.substrate.core.lifecycle.ShutdownCoordinator;
import org.jwcarman.substrate.core.notifier.DefaultNotifier;
import org.jwcarman.substrate.core.notifier.NotifierSpi;
import org.jwcarman.substrate.core.transform.PayloadTransformer;
import org.jwcarman.substrate.journal.Journal;
import org.jwcarman.substrate.journal.JournalEntry;
import org.jwcarman.substrate.journal.JournalFactory;
import tools.jackson.databind.json.JsonMapper;

/**
 * What subscribers see, through the public API, with a backend's real journals and a real notifier.
 * Two factories stand for two nodes.
 */
@DisplayNameGeneration(ReplaceUnderscores.class)
public abstract class JournalSubscriberContract {

  private static final Duration LONG = Duration.ofMinutes(10);
  private static final Duration SHORT = Duration.ofSeconds(1);
  private static final Duration SOON = Duration.ofSeconds(10);

  private final ShutdownCoordinator coordinator = new ShutdownCoordinator();
  private final String name = "contract-" + UUID.randomUUID();

  /** Called for the tests to override only. */
  protected JournalSubscriberContract() {}

  /**
   * Returns the backend to test: the same one each time, during a test.
   *
   * @return the backend
   */
  protected abstract JournalSpi spi();

  /**
   * Returns a notifier that is running.
   *
   * @return the notifier, the same one each time or another that reaches it
   */
  protected abstract NotifierSpi notifier();

  @AfterEach
  void cancel_the_subscriptions() {
    coordinator.stop();
  }

  @Test
  void a_subscriber_on_another_node_gets_every_entry_and_the_end() {
    var journal = node(LONG).create(name, String.class, LONG);
    journal.append("before", LONG);
    var subscription = connect(LONG).subscribeLast(10);

    // With no poll for hours, only a notice can bring these.
    assertThat(next(subscription)).isEqualTo("before");
    journal.append("one", LONG);
    assertThat(next(subscription)).isEqualTo("one");
    journal.append("two", LONG);
    journal.complete(LONG);
    assertThat(next(subscription)).isEqualTo("two");
    assertThat(subscription.next(SOON)).isInstanceOf(NextResult.Completed.class);
  }

  @Test
  void a_subscriber_that_comes_after_the_end_gets_everything() {
    var journal = node(LONG).create(name, String.class, LONG);
    String first = journal.append("one", LONG);
    journal.append("two", LONG);
    journal.append("three", LONG);
    journal.complete(LONG);

    var subscription = connect(LONG).subscribeAfter(first);

    assertThat(List.of(next(subscription), next(subscription))).containsExactly("two", "three");
    assertThat(subscription.next(SOON)).isInstanceOf(NextResult.Completed.class);
  }

  @Test
  void a_deletion_ends_subscribers_with_deleted() {
    var journal = node(LONG).create(name, String.class, LONG);
    journal.append("one", LONG);
    var subscription = connect(LONG).subscribe();
    settle();

    journal.delete();

    assertThat(subscription.next(SOON)).isInstanceOf(NextResult.Deleted.class);
  }

  @Test
  void deleting_a_journal_that_is_not_there_does_nothing() {
    var neverCreated = connect(LONG);
    assertThatCode(neverCreated::delete).doesNotThrowAnyException();

    var journal = node(LONG).create(name, String.class, LONG);
    journal.delete();
    assertThatCode(journal::delete).doesNotThrowAnyException();
    var deleted = connect(LONG);
    assertThatCode(deleted::delete).doesNotThrowAnyException();
  }

  @Test
  void an_expiry_ends_subscribers_with_expired() {
    node(SHORT).create(name, String.class, SHORT);

    var subscription = connect(SHORT).subscribe();

    assertThat(subscription.next(SOON)).isInstanceOf(NextResult.Expired.class);
  }

  @Test
  void subscribers_of_an_old_journal_get_nothing_of_the_new_one() {
    var factory = node(LONG);
    var old = factory.create(name, String.class, LONG);
    old.append("old", LONG);
    var subscription = connect(LONG).subscribe();
    settle();

    old.delete();
    var journal = factory.create(name, String.class, LONG);
    journal.append("new", LONG);
    var current = connect(LONG).subscribeLast(1);

    assertThat(subscription.next(SOON)).isInstanceOf(NextResult.Deleted.class);
    assertThat(next(current)).isEqualTo("new");
    journal.append("newer", LONG);
    assertThat(next(current)).isEqualTo("newer");
  }

  private Journal<String> connect(Duration pollInterval) {
    return node(pollInterval).connect(name, String.class);
  }

  private JournalFactory node(Duration pollInterval) {
    var codecs = new JacksonCodecFactory(JsonMapper.builder().build());
    return new DefaultJournalFactory(
        spi(),
        codecs,
        PayloadTransformer.IDENTITY,
        new DefaultNotifier(notifier(), codecs),
        JournalLimits.defaults(),
        pollInterval,
        LONG,
        coordinator);
  }

  private static String next(BlockingSubscription<JournalEntry<String>> subscription) {
    return switch (subscription.next(SOON)) {
      case NextResult.Value<JournalEntry<String>>(var entry) -> entry.data();
      case NextResult<JournalEntry<String>> other -> other.toString();
    };
  }

  /** Gives subscribers the time to begin waiting, so that they need the notice to wake up. */
  private static void settle() {
    await().pollDelay(Duration.ofMillis(300)).until(() -> true);
  }
}
