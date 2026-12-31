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
package org.jwcarman.substrate.core.subscription;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;
import org.jwcarman.codec.Codec;
import org.jwcarman.codec.jackson.JacksonCodecFactory;
import org.jwcarman.substrate.BlockingSubscription;
import org.jwcarman.substrate.NextResult;
import org.jwcarman.substrate.core.atom.AtomContext;
import org.jwcarman.substrate.core.atom.DefaultAtom;
import org.jwcarman.substrate.core.atom.RawAtom;
import org.jwcarman.substrate.core.journal.DefaultJournal;
import org.jwcarman.substrate.core.journal.JournalContext;
import org.jwcarman.substrate.core.journal.JournalLimits;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.core.lifecycle.ShutdownCoordinator;
import org.jwcarman.substrate.core.mailbox.DefaultMailbox;
import org.jwcarman.substrate.core.mailbox.MailboxContext;
import org.jwcarman.substrate.core.memory.atom.InMemoryAtomSpi;
import org.jwcarman.substrate.core.memory.journal.InMemoryJournalSpi;
import org.jwcarman.substrate.core.memory.mailbox.InMemoryMailboxSpi;
import org.jwcarman.substrate.core.memory.notifier.InMemoryNotifier;
import org.jwcarman.substrate.core.notifier.DefaultNotifier;
import org.jwcarman.substrate.core.notifier.Notifier;
import org.jwcarman.substrate.core.transform.PayloadTransformer;
import org.jwcarman.substrate.journal.JournalExpiredException;
import org.jwcarman.substrate.mailbox.MailboxExpiredException;
import tools.jackson.databind.json.JsonMapper;

/**
 * A delete removes the data first and sends its notice after that. The backends here hold the
 * delete until the subscription's feeder has read in between and found nothing.
 */
@DisplayNameGeneration(ReplaceUnderscores.class)
class DeletionNoticeTest {

  private static final String KEY = "substrate:test:deleted";
  private static final Duration TTL = Duration.ofMinutes(5);

  private static final Codec<String> STRINGS =
      new Codec<>() {
        @Override
        public byte[] encode(String value) {
          return value.getBytes(UTF_8);
        }

        @Override
        public String decode(byte[] bytes) {
          return new String(bytes, UTF_8);
        }
      };

  private final AtomicBoolean foundNothing = new AtomicBoolean();
  private final ShutdownCoordinator coordinator = new ShutdownCoordinator();
  private final Notifier notifier =
      new DefaultNotifier(
          new InMemoryNotifier(), new JacksonCodecFactory(JsonMapper.builder().build()));

  @Test
  void a_deleted_atom_is_not_reported_as_expired() {
    var spi =
        new InMemoryAtomSpi() {
          @Override
          public Optional<RawAtom> read(String key) {
            Optional<RawAtom> read = super.read(key);
            if (read.isEmpty()) {
              foundNothing.set(true);
            }
            return read;
          }

          @Override
          public void delete(String key) {
            super.delete(key);
            awaitReadAfterDelete();
          }
        };
    spi.create(KEY, STRINGS.encode("value"), "token", TTL);
    var atom =
        new DefaultAtom<>(
            new AtomContext(spi, PayloadTransformer.IDENTITY, notifier, TTL, coordinator),
            KEY,
            STRINGS,
            false);
    var subscription = atom.subscribe(atom.get());

    atom.delete();

    assertDeleted(subscription);
  }

  @Test
  void a_deleted_mailbox_is_not_reported_as_expired() {
    var spi =
        new InMemoryMailboxSpi() {
          @Override
          public Optional<byte[]> get(String key) {
            try {
              return super.get(key);
            } catch (MailboxExpiredException e) {
              foundNothing.set(true);
              throw e;
            }
          }

          @Override
          public void delete(String key) {
            super.delete(key);
            awaitReadAfterDelete();
          }
        };
    spi.create(KEY, TTL);
    var mailbox =
        new DefaultMailbox<>(
            new MailboxContext(spi, PayloadTransformer.IDENTITY, notifier, coordinator),
            KEY,
            STRINGS,
            false);
    var subscription = mailbox.subscribe();

    mailbox.delete();

    assertDeleted(subscription);
  }

  @Test
  void a_deleted_journal_is_not_reported_as_expired() {
    var spi =
        new InMemoryJournalSpi() {
          @Override
          public List<RawJournalEntry> readAfter(JournalRef journal, String afterId) {
            return noting(() -> super.readAfter(journal, afterId));
          }

          @Override
          public boolean isComplete(JournalRef journal) {
            return noting(() -> super.isComplete(journal));
          }

          @Override
          public boolean delete(JournalRef journal) {
            boolean removed = super.delete(journal);
            awaitReadAfterDelete();
            return removed;
          }
        };
    spi.create(KEY, TTL);
    var journal =
        new DefaultJournal<>(
            new JournalContext(
                spi, PayloadTransformer.IDENTITY, notifier, JournalLimits.defaults(), coordinator),
            KEY,
            STRINGS);
    journal.append("entry", TTL);
    var subscription = journal.subscribe();

    journal.delete();

    assertDeleted(subscription);
  }

  /** Any operation of the reader can be the one that finds the journal gone. */
  private <T> T noting(Supplier<T> operation) {
    try {
      return operation.get();
    } catch (JournalExpiredException e) {
      foundNothing.set(true);
      throw e;
    }
  }

  /** Returns a little after the read, by when the feeder has acted on it. */
  private void awaitReadAfterDelete() {
    await().atMost(Duration.ofSeconds(5)).untilTrue(foundNothing);
    await().pollDelay(Duration.ofMillis(50)).until(() -> true);
  }

  private static <T> void assertDeleted(BlockingSubscription<T> subscription) {
    assertThat(subscription.next(Duration.ofSeconds(5))).isInstanceOf(NextResult.Deleted.class);
  }
}
