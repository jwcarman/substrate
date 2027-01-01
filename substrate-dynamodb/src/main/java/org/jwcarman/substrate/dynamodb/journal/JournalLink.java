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

import java.time.Duration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;

/**
 * One item of a journal's chain. Each link has the number after the one before it, and carries the
 * state of the journal as of then, so the newest link is all there is to know about the journal.
 *
 * @param number the link's number, which is an entry's ID
 * @param mark tells the links of one writer from those of others
 * @param time when it was written, in milliseconds
 * @param deadline when the journal ends unless another link follows, or 0 for never
 * @param inactivity how long an entry keeps the journal alive, or 0 for ever
 * @param expires when the entry ends, or 0 for never
 * @param data the entry, or nothing for another kind
 */
record JournalLink(
    long number,
    Kind kind,
    String mark,
    long time,
    long deadline,
    long inactivity,
    long expires,
    SdkBytes data) {

  enum Kind {
    CREATED,
    ENTRY,
    COMPLETED,
    GONE
  }

  /** How long what has ended stays, for those who don't know yet that it has. */
  static final Duration KEPT = Duration.ofHours(1);

  /** The longest time that is added to a date: about 1,000 years. */
  private static final Duration LONGEST = Duration.ofDays(365_000);

  private static final String KIND = "kind";
  private static final String MARK = "mark";
  static final String TIME = "time";
  private static final String DEADLINE = "deadline";
  private static final String INACTIVITY = "inactivity";
  private static final String EXPIRES = "expires";
  private static final String DATA = "data";

  /** DynamoDB's own expiry, if it is turned on for the table, goes by this. In seconds. */
  private static final String TTL = "ttl";

  static JournalLink created(long number, Duration inactivityTtl) {
    long now = System.currentTimeMillis();
    return new JournalLink(
        number,
        Kind.CREATED,
        newMark(),
        now,
        after(now, inactivityTtl),
        millisOf(inactivityTtl),
        0,
        SdkBytes.fromByteArray(new byte[0]));
  }

  JournalLink thenEntry(byte[] entry, Duration entryTtl) {
    long now = System.currentTimeMillis();
    long until = inactivity == 0 ? 0 : now + inactivity;
    return new JournalLink(
        number + 1,
        Kind.ENTRY,
        newMark(),
        now,
        until,
        inactivity,
        after(now, entryTtl),
        SdkBytes.fromByteArray(entry));
  }

  JournalLink thenCompleted(Duration retentionTtl) {
    long now = System.currentTimeMillis();
    return then(Kind.COMPLETED, now, after(now, retentionTtl));
  }

  JournalLink thenGone() {
    return gone(number + 1);
  }

  static JournalLink gone(long number) {
    long now = System.currentTimeMillis();
    return new JournalLink(
        number, Kind.GONE, newMark(), now, now, 0, 0, SdkBytes.fromByteArray(new byte[0]));
  }

  private JournalLink then(Kind next, long now, long until) {
    return new JournalLink(
        number + 1,
        next,
        newMark(),
        now,
        until,
        inactivity,
        0,
        SdkBytes.fromByteArray(new byte[0]));
  }

  private static String newMark() {
    return UUID.randomUUID().toString();
  }

  /** Whether the journal lives, if this is its newest link. */
  boolean isLive() {
    return kind != Kind.GONE && (deadline == 0 || deadline > System.currentTimeMillis());
  }

  boolean isCompleted() {
    return kind == Kind.COMPLETED;
  }

  /** Whether this is an entry that can be read. */
  boolean isReadable() {
    return kind == Kind.ENTRY && (expires == 0 || expires > System.currentTimeMillis());
  }

  /** Forgets the data, for keeping the link in memory. */
  JournalLink withoutData() {
    return new JournalLink(
        number,
        kind,
        mark,
        time,
        deadline,
        inactivity,
        expires,
        SdkBytes.fromByteArray(new byte[0]));
  }

  Map<String, AttributeValue> toItem() {
    Map<String, AttributeValue> item = new HashMap<>();
    item.put(KIND, AttributeValue.fromS(kind.name().toLowerCase(Locale.ROOT)));
    item.put(MARK, AttributeValue.fromS(mark));
    item.put(TIME, JournalTable.number(time));
    item.put(INACTIVITY, JournalTable.number(inactivity));
    item.put(DATA, AttributeValue.fromB(data));
    if (deadline != 0) {
      item.put(DEADLINE, JournalTable.number(deadline));
    }
    if (expires != 0) {
      item.put(EXPIRES, JournalTable.number(expires));
    }
    if (deadline != 0 && expires != 0) {
      // Entries only. If the link that ended the journal went before them, it would live again.
      long last = Math.max(deadline, expires) + KEPT.toMillis();
      item.put(TTL, JournalTable.number(Math.ceilDiv(last, 1_000L)));
    }
    return item;
  }

  static JournalLink of(Map<String, AttributeValue> item) {
    return new JournalLink(
        JournalTable.numberIn(item, JournalTable.NUMBER),
        Kind.valueOf(item.get(KIND).s().toUpperCase(Locale.ROOT)),
        item.get(MARK).s(),
        JournalTable.numberIn(item, TIME),
        JournalTable.numberIn(item, DEADLINE),
        JournalTable.numberIn(item, INACTIVITY),
        JournalTable.numberIn(item, EXPIRES),
        item.get(DATA).b());
  }

  /** Returns a time from now in milliseconds, or 0, which is none, for a TTL of zero. */
  private static long after(long now, Duration ttl) {
    return ttl.isZero() ? 0 : now + millisOf(ttl);
  }

  /** The TTL in milliseconds, rounded up, so that a short one doesn't become none. */
  private static long millisOf(Duration ttl) {
    return ttl.compareTo(LONGEST) > 0 ? LONGEST.toMillis() : ttl.plusNanos(999_999).toMillis();
  }
}
