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
package org.jwcarman.substrate.dynamodb.journal;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.jwcarman.substrate.dynamodb.journal.JournalTable.Page;

/**
 * Reads entries, without ever skipping one.
 *
 * <p>DynamoDB doesn't promise that what a query returns was all there at one moment: a link can be
 * missing although one that was written after it is there. The numbers tell, since they have no
 * gaps when they are written. What is still missing when it is read again was removed.
 */
final class JournalReader {

  private static final int PAGE = 1_000;

  /** Stands for a number that isn't known. */
  private static final long ANY = -1;

  private final JournalTable table;
  private final JournalChain chain;

  JournalReader(JournalTable table, JournalChain chain) {
    this.table = table;
    this.chain = chain;
  }

  /**
   * Links that were read together.
   *
   * @param last the number that reading goes on from
   * @param complete whether no number was missing
   */
  private record Stretch(List<JournalLink> links, long last, boolean hasMore, boolean complete) {}

  /**
   * Returns the entries after a number, at least one if there is any.
   *
   * @return nothing if the journal is gone
   */
  Optional<List<JournalLink>> after(String token, long number) {
    long from = number;
    while (true) {
      Stretch read = read(token, from, true, PAGE, from == 0 ? ANY : from + 1);
      if (!isStillLive(token, from, read)) {
        return Optional.empty();
      }
      List<JournalLink> entries = read.links().stream().filter(JournalLink::isReadable).toList();
      if (!entries.isEmpty() || !read.hasMore()) {
        return Optional.of(entries);
      }
      from = read.last();
    }
  }

  private boolean isStillLive(String token, long from, Stretch read) {
    if (read.hasMore() || !read.complete()) {
      return isLive(token);
    }
    if (read.links().isEmpty()) {
      // Nothing came after that number, so what was the newest from there on still is.
      Optional<JournalLink> newest = chain.remembered(token).filter(link -> link.number() >= from);
      newest.ifPresent(link -> chain.remember(token, link));
      return newest.map(JournalLink::isLive).orElseGet(() -> isLive(token));
    }
    JournalLink newest = read.links().getLast();
    chain.remember(token, newest);
    return newest.isLive();
  }

  /**
   * Returns the last entries, the oldest first.
   *
   * @return nothing if the journal is gone
   */
  Optional<List<JournalLink>> last(String token, int count) {
    Optional<JournalLink> newest = Optional.empty();
    List<JournalLink> entries = new ArrayList<>();
    boolean sure = true;
    boolean more = true;
    long before = Long.MAX_VALUE;
    long expected = ANY;
    while (more && (entries.size() < count || newest.isEmpty())) {
      // One more than are wanted, for the link that completed the journal.
      int limit = (int) Math.min(PAGE, Math.max(count, 0) - (long) entries.size() + 1);
      Stretch read = read(token, before, false, limit, expected);
      if (newest.isEmpty()) {
        newest = read.links().stream().findFirst();
        newest.ifPresent(link -> chain.remember(token, link));
      } else {
        sure = false;
      }
      sure &= read.complete();
      read.links().stream().filter(JournalLink::isReadable).forEach(entries::add);
      more = read.hasMore();
      before = read.last();
      expected = before - 1;
    }
    if (newest.filter(JournalLink::isLive).isEmpty() || (!sure && !isLive(token))) {
      return Optional.empty();
    }
    return Optional.of(entries.stream().limit(Math.max(count, 0)).toList().reversed());
  }

  /** Whoever removes links ends the journal first. So if it lives now, none was missing before. */
  private boolean isLive(String token) {
    return chain.newest(token).filter(JournalLink::isLive).isPresent();
  }

  /**
   * Reads links from a number on, exclusive, in either direction.
   *
   * @param expected the number of the first link
   */
  private Stretch read(String token, long from, boolean ascending, int limit, long expected) {
    Page page = page(token, from, ascending, limit);
    List<JournalLink> links = page.links();
    int found = withoutGap(links, ascending, expected);
    if (links.isEmpty() || found == links.size()) {
      return new Stretch(links, lastOf(links, from), page.hasMore(), true);
    }
    long last = links.getLast().number();
    long before = found == 0 ? from : links.get(found - 1).number();
    Page again =
        ascending
            ? table.links(token, before + 1, last, true, PAGE)
            : table.links(token, last, before - 1, false, PAGE);
    List<JournalLink> all = new ArrayList<>(links.subList(0, found));
    all.addAll(again.links());
    return again.hasMore()
        ? new Stretch(all, lastOf(all, before), true, false)
        : new Stretch(all, last, page.hasMore(), false);
  }

  private Page page(String token, long from, boolean ascending, int limit) {
    if (ascending) {
      return from == Long.MAX_VALUE
          ? new Page(List.of(), false)
          : table.links(token, from + 1, Long.MAX_VALUE, true, limit);
    }
    return table.links(token, 1, from - 1, false, limit);
  }

  private static long lastOf(List<JournalLink> links, long otherwise) {
    return links.isEmpty() ? otherwise : links.getLast().number();
  }

  /** Returns how many links there are before the first gap. */
  private static int withoutGap(List<JournalLink> links, boolean ascending, long expected) {
    long next = expected;
    for (int i = 0; i < links.size(); i++) {
      JournalLink link = links.get(i);
      boolean isFirst = ascending && link.kind() == JournalLink.Kind.CREATED;
      if (next != ANY && link.number() != next && !isFirst) {
        return i;
      }
      next = link.number() + (ascending ? 1 : -1);
    }
    return links.size();
  }
}
