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
import java.util.Map;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.QueryRequest;
import software.amazon.awssdk.services.dynamodb.model.UpdateItemRequest;

/**
 * Removes ended journals, in two steps. First go the entries. The last link stays for an hour, so
 * that whoever still believes that the journal lives finds out. Then goes everything else.
 *
 * <p>Each journal has a time at which it is looked at again. It is not moved with every append, so
 * a journal can turn out to live.
 */
final class JournalSweep {

  private static final Logger log = LoggerFactory.getLogger(JournalSweep.class);

  private static final Duration SOONEST_NEXT_LOOK = Duration.ofMinutes(5);
  private static final Duration LATEST_NEXT_LOOK = Duration.ofDays(1);
  private static final int PAGE = 100;

  private static final String SWEPT = "swept";

  private static final String SAME_TOKEN = "#token = :token";
  private static final String NOT_SWEPT = " AND attribute_not_exists(#swept)";

  private final JournalTable table;
  private final JournalChain chain;

  JournalSweep(JournalTable table, JournalChain chain) {
    this.table = table;
    this.chain = chain;
  }

  /**
   * Makes sure that a journal is looked at soon after it ends. Called before it is ended, so that a
   * crash in between does no harm.
   */
  void lookAgain(String key, String token, long end) {
    long due = Math.max(end, System.currentTimeMillis() + JournalChain.YOUNG.toMillis());
    update(
        JournalTable.key(key, 0),
        token,
        "SET #due = :due",
        NOT_SWEPT + " AND (attribute_not_exists(#due) OR #due > :due)",
        Map.of(":due", JournalTable.number(due)));
  }

  /** Takes steps for journals that are due, and returns how many. */
  int sweep(int most) {
    int steps = 0;
    for (int shard = 0; shard < JournalNames.SHARDS && steps < most; shard++) {
      for (Map<String, AttributeValue> found : due(shard)) {
        steps += tryStep(found) ? 1 : 0;
        if (steps == most) {
          break;
        }
      }
    }
    return steps;
  }

  /**
   * A journal that can't be removed now, for example because it is large, must not stop the rest.
   */
  private boolean tryStep(Map<String, AttributeValue> found) {
    Map<String, AttributeValue> key =
        Map.of(
            JournalTable.PARTITION, found.get(JournalTable.PARTITION),
            JournalTable.NUMBER, found.get(JournalTable.NUMBER));
    Map<String, AttributeValue> item = read(key);
    // The index can be a little behind.
    if (item.isEmpty()
        || JournalTable.numberIn(item, JournalTable.DUE) > System.currentTimeMillis()) {
      return false;
    }
    try {
      return step(key, item);
    } catch (RuntimeException e) {
      log.warn(
          "Removing what is left of journal '{}' failed; it is tried again later",
          key.get(JournalTable.PARTITION).s(),
          e);
      // If this fails too, it isn't about one journal, and the sweep ends.
      postpone(key, item, System.currentTimeMillis() + SOONEST_NEXT_LOOK.toMillis());
      return false;
    }
  }

  private Map<String, AttributeValue> read(Map<String, AttributeValue> key) {
    return table
        .client()
        .getItem(
            GetItemRequest.builder().tableName(table.name()).key(key).consistentRead(true).build())
        .item();
  }

  private Iterable<Map<String, AttributeValue>> due(int shard) {
    return table
        .client()
        .queryPaginator(
            QueryRequest.builder()
                .tableName(table.name())
                .indexName(JournalTable.DUE_INDEX)
                .keyConditionExpression("#shard = :shard AND #due <= :now")
                .expressionAttributeNames(
                    Map.of("#shard", JournalTable.SHARD, "#due", JournalTable.DUE))
                .expressionAttributeValues(
                    Map.of(
                        ":shard", JournalTable.number(shard),
                        ":now", JournalTable.number(System.currentTimeMillis())))
                .limit(PAGE)
                .build())
        .items();
  }

  private boolean step(Map<String, AttributeValue> key, Map<String, AttributeValue> item) {
    String token = JournalNames.tokenOf(item);
    if (item.containsKey(SWEPT)) {
      removeAll(token);
      return remove(key, token);
    }
    JournalLink last = chain.bury(token, JournalNames.startOf(item));
    long now = System.currentTimeMillis();
    if (last.isLive()) {
      postpone(key, item, nextLook(last));
      return false;
    }
    table.removeLinks(token, last.number() - 1, now - JournalChain.YOUNG.toMillis());
    return update(
        key,
        token,
        "SET #due = :due, #swept = :swept",
        NOT_SWEPT,
        Map.of(
            ":due", JournalTable.number(now + JournalLink.KEPT.toMillis()),
            ":swept", JournalTable.number(now)));
  }

  private static long nextLook(JournalLink last) {
    long now = System.currentTimeMillis();
    long end = last.deadline() == 0 ? now + LATEST_NEXT_LOOK.toMillis() : last.deadline();
    return Math.max(now + SOONEST_NEXT_LOOK.toMillis(), end);
  }

  private void postpone(
      Map<String, AttributeValue> key, Map<String, AttributeValue> item, long due) {
    update(
        key,
        JournalNames.tokenOf(item),
        "SET #due = :due",
        " AND #due = :seen",
        Map.of(":due", JournalTable.number(due), ":seen", item.get(JournalTable.DUE)));
  }

  /** The last link goes last. If it went before others, the journal would live again. */
  private void removeAll(String token) {
    Optional<JournalLink> last = chain.newest(token);
    if (last.isPresent()) {
      table.removeLinks(token, last.get().number() - 1, Long.MAX_VALUE);
      table.removeLinks(token, last.get().number(), Long.MAX_VALUE);
    }
  }

  private boolean remove(Map<String, AttributeValue> key, String token) {
    try {
      table
          .client()
          .deleteItem(
              DeleteItemRequest.builder()
                  .tableName(table.name())
                  .key(key)
                  .conditionExpression(SAME_TOKEN)
                  .expressionAttributeNames(Map.of("#token", JournalNames.TOKEN))
                  .expressionAttributeValues(Map.of(":token", AttributeValue.fromS(token)))
                  .build());
      return true;
    } catch (ConditionalCheckFailedException _) {
      return false; // Another node was faster.
    }
  }

  /** Changes a journal's item, unless it is another journal's by now or the condition fails. */
  private boolean update(
      Map<String, AttributeValue> key,
      String token,
      String change,
      String condition,
      Map<String, AttributeValue> values) {
    Map<String, AttributeValue> all = new HashMap<>(values);
    all.put(":token", AttributeValue.fromS(token));
    try {
      table
          .client()
          .updateItem(
              UpdateItemRequest.builder()
                  .tableName(table.name())
                  .key(key)
                  .updateExpression(change)
                  .conditionExpression(SAME_TOKEN + condition)
                  .expressionAttributeNames(
                      (change + condition).contains("#swept")
                          ? Map.of(
                              "#token", JournalNames.TOKEN,
                              "#due", JournalTable.DUE,
                              "#swept", SWEPT)
                          : Map.of("#token", JournalNames.TOKEN, "#due", JournalTable.DUE))
                  .expressionAttributeValues(all)
                  .build());
      return true;
    } catch (ConditionalCheckFailedException _) {
      return false;
    }
  }
}
