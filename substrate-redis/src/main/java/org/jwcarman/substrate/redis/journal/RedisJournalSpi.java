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
package org.jwcarman.substrate.redis.journal;

import static java.util.stream.Collectors.collectingAndThen;
import static java.util.stream.Collectors.toList;

import io.lettuce.core.api.sync.RedisCommands;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.jwcarman.substrate.core.journal.AbstractJournalSpi;
import org.jwcarman.substrate.core.journal.JournalIdOrder;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.core.journal.RawJournalEntry;
import org.jwcarman.substrate.journal.JournalAlreadyExistsException;
import org.jwcarman.substrate.journal.JournalCompletedException;
import org.jwcarman.substrate.journal.JournalExpiredException;

/**
 * Journals in Redis. Each has two keys, a hash that is its record and a stream of its entries, and
 * both expire with the journal. Every operation is one script, so that nothing can come between
 * looking at the record and what is done then. Entries carry their own expiry, which reads go by.
 */
public class RedisJournalSpi extends AbstractJournalSpi {

  /** How many entries one script reads at most, since nothing else runs in the meantime. */
  private static final int PAGE = 100;

  private final RedisCommands<String, String> commands;
  private final long maxLen;

  /**
   * Creates the backend.
   *
   * @param commands runs commands on one Redis server
   * @param prefix what the keys of journals begin with
   * @param maxLen about how many entries a journal keeps; the oldest go first
   */
  public RedisJournalSpi(RedisCommands<String, String> commands, String prefix, long maxLen) {
    super(prefix);
    this.commands = commands;
    this.maxLen = maxLen;
  }

  @Override
  public JournalRef create(String key, Duration inactivityTtl) {
    JournalRef journal = new JournalRef(key, UUID.randomUUID().toString());
    create(journal, inactivityTtl);
    return journal;
  }

  void create(JournalRef journal, Duration inactivityTtl) {
    Object status = run(RedisJournalScripts.CREATE, journal, millisOf(inactivityTtl)).getFirst();
    if (RedisJournalScripts.TAKEN.equals(status)) {
      throw new JournalAlreadyExistsException(journal.key());
    }
  }

  @Override
  public Optional<JournalRef> find(String key) {
    List<Object> result = run(RedisJournalScripts.FIND, JournalRef.untold(key));
    return RedisJournalScripts.GONE.equals(result.getFirst())
        ? Optional.empty()
        : Optional.of(new JournalRef(key, (String) result.get(1)));
  }

  @Override
  public String append(JournalRef journal, byte[] data, Duration entryTtl) {
    List<Object> result =
        runOnLive(
            RedisJournalScripts.APPEND,
            journal,
            Base64.getEncoder().encodeToString(data),
            millisOf(entryTtl),
            Long.toString(maxLen));
    if (RedisJournalScripts.COMPLETED.equals(result.getFirst())) {
      throw new JournalCompletedException(journal.key());
    }
    return (String) result.get(1);
  }

  @Override
  public Comparator<String> idOrder() {
    return JournalIdOrder.byNumberAndSequence();
  }

  @Override
  public List<RawJournalEntry> readAfter(JournalRef journal, String afterId) {
    String position = afterId;
    while (true) {
      Page page = read(RedisJournalScripts.READ_AFTER, journal, position, PAGE);
      List<RawJournalEntry> living = page.living(journal.key());
      if (!living.isEmpty() || page.entries().isEmpty()) {
        return living;
      }
      position = page.lastId();
    }
  }

  @Override
  public List<RawJournalEntry> readLast(JournalRef journal, int count) {
    List<RawJournalEntry> backwards = new ArrayList<>();
    String end = "+";
    int size = Math.clamp(count, 1, PAGE);
    while (true) {
      Page page = read(RedisJournalScripts.READ_BACKWARDS, journal, end, size);
      backwards.addAll(page.living(journal.key()));
      if (backwards.size() >= count || page.entries().isEmpty()) {
        return backwards.stream().limit(count).collect(collectingAndThen(toList(), List::reversed));
      }
      end = "(" + page.lastId();
      size = PAGE;
    }
  }

  @Override
  public void complete(JournalRef journal, Duration retentionTtl) {
    runOnLive(RedisJournalScripts.COMPLETE, journal, millisOf(retentionTtl));
  }

  @Override
  public boolean isComplete(JournalRef journal) {
    return RedisJournalScripts.COMPLETED.equals(
        runOnLive(RedisJournalScripts.IS_COMPLETE, journal).getFirst());
  }

  @Override
  public boolean delete(JournalRef journal) {
    return RedisJournalScripts.OK.equals(run(RedisJournalScripts.DELETE, journal).getFirst());
  }

  private Page read(RedisScript script, JournalRef journal, String position, int count) {
    List<Object> result = runOnLive(script, journal, position, Integer.toString(count));
    return new Page(
        Long.parseLong((String) result.get(1)),
        ((List<?>) result.get(2)).stream().map(StoredEntry::of).toList());
  }

  private List<Object> runOnLive(RedisScript script, JournalRef journal, String... arguments) {
    List<Object> result = run(script, journal, arguments);
    if (RedisJournalScripts.GONE.equals(result.getFirst())) {
      throw new JournalExpiredException(journal.key());
    }
    return result;
  }

  private List<Object> run(RedisScript script, JournalRef journal, String... arguments) {
    String[] all = new String[arguments.length + 1];
    all[0] = journal.token();
    System.arraycopy(arguments, 0, all, 1, arguments.length);
    // Redis Cluster puts keys with the same text in braces on one node, as a script needs them.
    String tag = "{" + journal.key() + "}";
    return script.run(commands, List.of(tag + ":record", tag + ":entries"), all);
  }

  /** A TTL in milliseconds, of which a very short one is still one. Zero means none. */
  private static String millisOf(Duration ttl) {
    return Long.toString(ttl.isZero() ? 0 : Math.max(1, ttl.toMillis()));
  }

  /** What one script read, and when by the clock of Redis. */
  private record Page(long now, List<StoredEntry> entries) {

    String lastId() {
      return entries.getLast().id();
    }

    List<RawJournalEntry> living(String key) {
      return entries.stream()
          .filter(entry -> entry.expires().isEmpty() || Long.parseLong(entry.expires()) > now)
          .map(entry -> entry.toRaw(key))
          .toList();
    }
  }

  private record StoredEntry(String id, String data, String expires) {

    /** From an ID, and a list of names and values as {@code append} wrote them. */
    static StoredEntry of(Object reply) {
      List<?> entry = (List<?>) reply;
      List<?> fields = (List<?>) entry.get(1);
      return new StoredEntry(
          (String) entry.getFirst(), (String) fields.get(1), (String) fields.get(3));
    }

    /** The ID begins with the time of the append. */
    RawJournalEntry toRaw(String key) {
      Instant appended = Instant.ofEpochMilli(Long.parseLong(id.substring(0, id.indexOf('-'))));
      return new RawJournalEntry(id, key, Base64.getDecoder().decode(data), appended);
    }
  }
}
