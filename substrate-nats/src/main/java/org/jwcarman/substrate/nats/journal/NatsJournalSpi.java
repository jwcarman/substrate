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
package org.jwcarman.substrate.nats.journal;

import io.nats.client.Connection;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.jwcarman.substrate.core.journal.AbstractJournalSpi;
import org.jwcarman.substrate.core.journal.JournalIdOrder;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.journal.JournalAlreadyExistsException;
import org.jwcarman.substrate.journal.JournalCompletedException;
import org.jwcarman.substrate.journal.JournalExpiredException;
import org.jwcarman.substrate.nats.journal.JournalMessage.Kind;
import org.jwcarman.substrate.nats.journal.JournalPositions.Position;

/**
 * Journals in one JetStream stream. The last message of a journal is its record: it tells whether
 * the journal lives, and is completed. Whoever writes names the message that has to be the last
 * one, and looks again if NATS refuses because it no longer is. A node that appends again to the
 * same journal tries the message it wrote before.
 */
public class NatsJournalSpi extends AbstractJournalSpi {

  /** How many messages one read takes from NATS at most. */
  private static final int PAGE = 1_000;

  /** How many messages to fetch one by one, rather than through a consumer. */
  private static final int FEW = 8;

  private static final int FEW_FROM_THE_END = 100;

  private static final int REMEMBERED_JOURNALS = 10_000;

  private final JournalStream stream;
  private final ServerClock clock;
  private final JournalPositions positions;

  /**
   * Creates the backend, and its stream if there is none yet.
   *
   * @param connection the connection to NATS
   * @param prefix what the keys of journals begin with
   * @param streamName the stream that holds the journals
   * @param maxMessages how many messages NATS keeps of each journal; the oldest go first
   * @param fetchTimeout how long a message may take to arrive before a read has failed
   * @param tailBatchSize how many messages a read asks for at a time
   * @throws IllegalStateException if the server is older than 2.11, or the stream is not one for
   *     journals of this version
   */
  public NatsJournalSpi(
      Connection connection,
      String prefix,
      String streamName,
      long maxMessages,
      Duration fetchTimeout,
      int tailBatchSize) {
    super(prefix);
    this.stream =
        new JournalStream(connection, streamName, maxMessages, fetchTimeout, tailBatchSize);
    this.clock = new ServerClock(stream::time, System::nanoTime);
    this.positions = new JournalPositions(REMEMBERED_JOURNALS, System::nanoTime);
  }

  @Override
  public JournalRef create(String key, Duration inactivityTtl) {
    JournalMessage created = JournalMessage.created(inactivityTtl);
    while (true) {
      Optional<StoredMessage> last = stream.last(key);
      if (last.filter(message -> message.isLive(clock.now())).isPresent()) {
        throw new JournalAlreadyExistsException(key);
      }
      long expected = last.map(StoredMessage::sequence).orElse(0L);
      long sent = positions.now();
      Instant deadline = deadlineFrom(clock.now(), created.inactivity());
      OptionalLong start = stream.publish(key, created, expected);
      if (start.isPresent()) {
        if (expected > 0) {
          discardBefore(key, start.getAsLong());
        }
        JournalRef journal = new JournalRef(key, Long.toString(start.getAsLong()));
        positions.remember(journal, start.getAsLong(), created.inactivity(), sent, deadline);
        return journal;
      }
    }
  }

  @Override
  public Optional<JournalRef> find(String key) {
    return stream
        .last(key)
        .filter(last -> last.isLive(clock.now()))
        .map(last -> new JournalRef(key, Long.toString(last.start())));
  }

  @Override
  public String append(JournalRef journal, byte[] data, Duration entryTtl) {
    return positions.inTurn(journal, () -> appendInTurn(journal, data, entryTtl));
  }

  private String appendInTurn(JournalRef journal, byte[] data, Duration entryTtl) {
    Optional<Position> known = positions.of(journal);
    // Whatever happens until there is an answer, the position is no longer to be relied on.
    positions.forget(journal);
    if (known.isPresent()) {
      Position last = known.get();
      JournalMessage entry =
          JournalMessage.entry(
              Long.parseLong(journal.token()), last.inactivity(), entryTtl, last.deadline(), data);
      OptionalLong id = publishEntry(journal, entry, last.sequence());
      if (id.isPresent()) {
        return Long.toString(id.getAsLong());
      }
    }
    while (true) {
      StoredMessage last = lastOf(journal);
      if (last.kind() == Kind.COMPLETED) {
        throw new JournalCompletedException(journal.key());
      }
      OptionalLong id = publishEntry(journal, last.thenEntry(data, entryTtl), last.sequence());
      if (id.isPresent()) {
        return Long.toString(id.getAsLong());
      }
    }
  }

  private OptionalLong publishEntry(JournalRef journal, JournalMessage entry, long expectedLast) {
    long sent = positions.now();
    Instant deadline = deadlineFrom(clock.now(), entry.inactivity());
    OptionalLong id = stream.publish(journal.key(), entry, expectedLast);
    if (id.isPresent()) {
      requireInTime(journal, entry, id.getAsLong());
      positions.remember(journal, id.getAsLong(), entry.inactivity(), sent, deadline);
    }
    return id;
  }

  /** The journal ends no earlier than that, since NATS stores a message after it was sent. */
  private static Instant deadlineFrom(Instant sent, Duration inactivity) {
    return inactivity.isZero() ? JournalMessage.NEVER : sent.plus(inactivity);
  }

  /** Makes sure that the journal hadn't expired by the time NATS stored a message. */
  private void requireInTime(JournalRef journal, JournalMessage message, long sequence) {
    if (!clock.now().isBefore(message.deadline())
        && stream.get(sequence).filter(StoredMessage::isInTime).isEmpty()) {
      throw new JournalExpiredException(journal.key());
    }
  }

  @Override
  public Comparator<String> idOrder() {
    return JournalIdOrder.byNumber();
  }

  @Override
  public List<RawJournalEntry> readAfter(JournalRef journal, String afterId) {
    StoredMessage last = lastOf(journal);
    long after = Math.max(Long.parseLong(afterId), last.start());
    if (last.sequence() <= after) {
      return List.of();
    }
    Optional<List<StoredMessage>> few = fewAfter(after, last);
    if (few.isPresent()) {
      return entries(journal, few.get());
    }
    while (after < last.sequence()) {
      List<StoredMessage> page = stream.read(journal.key(), after + 1, last.sequence(), PAGE);
      List<RawJournalEntry> entries = entries(journal, page);
      if (page.isEmpty() || !entries.isEmpty()) {
        return entries;
      }
      after = page.getLast().sequence();
    }
    return List.of();
  }

  /**
   * Goes back from the last message to a position. A subscriber that keeps up is usually only one
   * message behind, and has all it needs then.
   *
   * @return the messages after the position, or nothing if they are more than a few or some are
   *     gone
   */
  private Optional<List<StoredMessage>> fewAfter(long after, StoredMessage last) {
    Deque<StoredMessage> messages = new ArrayDeque<>(List.of(last));
    while (messages.getFirst().previous() > after) {
      Optional<StoredMessage> previous =
          messages.size() < FEW ? stream.get(messages.getFirst().previous()) : Optional.empty();
      if (previous.isEmpty()) {
        return Optional.empty();
      }
      messages.addFirst(previous.get());
    }
    return Optional.of(List.copyOf(messages));
  }

  @Override
  public List<RawJournalEntry> readLast(JournalRef journal, int count) {
    StoredMessage last = lastOf(journal);
    return fewFromTheEnd(journal, last, count)
        .orElseGet(() -> {
          List<RawJournalEntry> all = readAll(journal, last);
          return List.copyOf(all.subList(Math.max(0, all.size() - count), all.size()));
        });
  }

  /** Goes back from the last message until there are enough entries, or the journal begins. */
  private Optional<List<RawJournalEntry>> fewFromTheEnd(
      JournalRef journal, StoredMessage last, int count) {
    if (count > FEW_FROM_THE_END) {
      return Optional.empty();
    }
    Deque<RawJournalEntry> found = new ArrayDeque<>();
    StoredMessage message = last;
    for (int i = 0; i < FEW_FROM_THE_END; i++) {
      entries(journal, List.of(message)).forEach(found::addFirst);
      if (found.size() == count || message.sequence() == last.start()) {
        return Optional.of(List.copyOf(found));
      }
      Optional<StoredMessage> previous = stream.get(message.previous());
      if (previous.isEmpty()) {
        return Optional.empty();
      }
      message = previous.get();
    }
    return Optional.empty();
  }

  private List<RawJournalEntry> readAll(JournalRef journal, StoredMessage last) {
    List<RawJournalEntry> all = new ArrayList<>();
    long after = last.start();
    while (after < last.sequence()) {
      List<StoredMessage> page = stream.read(journal.key(), after + 1, last.sequence(), PAGE);
      if (page.isEmpty()) {
        break;
      }
      all.addAll(entries(journal, page));
      after = page.getLast().sequence();
    }
    return all;
  }

  private List<RawJournalEntry> entries(JournalRef journal, List<StoredMessage> messages) {
    Instant now = clock.now();
    return messages.stream()
        .filter(message -> message.isReadable(now))
        .map(message ->
            new RawJournalEntry(
                Long.toString(message.sequence()),
                journal.key(),
                message.message().data(),
                message.time()))
        .toList();
  }

  @Override
  public void complete(JournalRef journal, Duration retentionTtl) {
    while (true) {
      StoredMessage last = lastOf(journal);
      JournalMessage completed = last.thenCompleted(retentionTtl, clock.now());
      OptionalLong sequence = stream.publish(journal.key(), completed, last.sequence());
      if (sequence.isPresent()) {
        requireInTime(journal, completed, sequence.getAsLong());
        return;
      }
    }
  }

  @Override
  public boolean isComplete(JournalRef journal) {
    return lastOf(journal).kind() == Kind.COMPLETED;
  }

  @Override
  public boolean delete(JournalRef journal) {
    while (true) {
      Optional<StoredMessage> last = liveLastOf(journal);
      if (last.isEmpty()) {
        return false;
      }
      OptionalLong deleted =
          stream.publish(journal.key(), last.get().thenDeleted(clock.now()), last.get().sequence());
      if (deleted.isPresent()) {
        discardBefore(journal.key(), deleted.getAsLong() + 1);
        return true;
      }
    }
  }

  /** Removes what is left of journals that have ended, up to the message that shows it. */
  @Override
  public int sweep(int maxToSweep) {
    Instant now = clock.now();
    List<Map.Entry<String, StoredMessage>> ended =
        stream.lastOfEach().entrySet().stream()
            .filter(last -> !last.getValue().isLive(now))
            .limit(maxToSweep)
            .toList();
    ended.forEach(last -> stream.purgeBefore(last.getKey(), last.getValue().sequence() + 1));
    return ended.size();
  }

  /** Nothing is wrong if this fails: what stays has no effect any more, and is swept later. */
  private void discardBefore(String key, long sequence) {
    try {
      stream.purgeBefore(stream.subjectOf(key), sequence);
    } catch (RuntimeException _) {
      // See above.
    }
  }

  private StoredMessage lastOf(JournalRef journal) {
    return liveLastOf(journal).orElseThrow(() -> new JournalExpiredException(journal.key()));
  }

  private Optional<StoredMessage> liveLastOf(JournalRef journal) {
    return stream
        .last(journal.key())
        .filter(last -> Long.toString(last.start()).equals(journal.token()))
        .filter(last -> last.isLive(clock.now()));
  }
}
