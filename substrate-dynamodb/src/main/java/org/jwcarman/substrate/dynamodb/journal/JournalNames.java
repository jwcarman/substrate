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
import java.util.UUID;
import org.jwcarman.substrate.core.journal.JournalRef;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException;
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest;
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest;
import software.amazon.awssdk.services.dynamodb.model.ReturnValuesOnConditionCheckFailure;

/**
 * The items that tell which journal has a name. A journal that lost its name to a new one gets an
 * item of its own, so that the sweep still finds it.
 */
final class JournalNames {

  static final String TOKEN = "token";

  /** The number of a journal's first link. */
  static final String START = "start";

  private static final String LEFTOVER = "leftover:";
  private static final int SHARDS = 4;

  private final JournalTable table;
  private final JournalChain chain;

  JournalNames(JournalTable table, JournalChain chain) {
    this.table = table;
    this.chain = chain;
  }

  /**
   * Creates a journal.
   *
   * @return the journal, or nothing if the name is taken
   */
  Optional<JournalRef> create(String key, Duration inactivityTtl) {
    String token = UUID.randomUUID().toString();
    while (true) {
      long start = System.currentTimeMillis() * 1_000_000;
      JournalLink first = JournalLink.created(start, inactivityTtl);
      Optional<Map<String, AttributeValue>> other =
          table.putIfFree(key, 0, name(token, first)).filter(item -> !token.equals(tokenOf(item)));
      if (other.isPresent()) {
        JournalLink last = chain.bury(tokenOf(other.get()), startOf(other.get()));
        if (last.isLive()) {
          return Optional.empty();
        }
        first = JournalLink.created(Math.max(start, last.number()), inactivityTtl);
        Optional<String> owner = replace(key, other.get(), token, first);
        if (owner.isEmpty()) {
          continue; // The sweep was faster, so the name is free.
        }
        if (!owner.get().equals(token)) {
          return Optional.empty();
        }
      }
      // Until now this journal wasn't there yet. Others may have buried it and taken the name.
      JournalLink added = table.add(token, first);
      if (!added.mark().equals(first.mark())) {
        return Optional.empty();
      }
      chain.remember(token, added);
      return Optional.of(new JournalRef(key, token));
    }
  }

  /**
   * Gives a dead journal's name to a new one.
   *
   * @return the token of the journal that has the name now, or nothing if none has it
   */
  private Optional<String> replace(
      String key, Map<String, AttributeValue> dead, String token, JournalLink first) {
    String old = tokenOf(dead);
    table.putIfFree(LEFTOVER + old, 0, leftover(old, startOf(dead)));
    Map<String, AttributeValue> item = new HashMap<>(name(token, first));
    item.putAll(JournalTable.key(key, 0));
    try {
      table
          .client()
          .putItem(
              PutItemRequest.builder()
                  .tableName(table.name())
                  .item(item)
                  .conditionExpression("#token = :old")
                  .expressionAttributeNames(Map.of("#token", TOKEN))
                  .expressionAttributeValues(Map.of(":old", AttributeValue.fromS(old)))
                  .returnValuesOnConditionCheckFailure(ReturnValuesOnConditionCheckFailure.ALL_OLD)
                  .build());
      return Optional.of(token);
    } catch (ConditionalCheckFailedException e) {
      return e.hasItem() ? Optional.of(tokenOf(e.item())) : Optional.empty();
    }
  }

  private static Map<String, AttributeValue> name(String token, JournalLink first) {
    Map<String, AttributeValue> item = new HashMap<>(common(token, first.number()));
    if (first.deadline() != 0) {
      item.put(JournalTable.DUE, JournalTable.number(first.deadline()));
    }
    return item;
  }

  private static Map<String, AttributeValue> leftover(String token, long start) {
    Map<String, AttributeValue> item = new HashMap<>(common(token, start));
    item.put(JournalTable.DUE, JournalTable.number(System.currentTimeMillis()));
    return item;
  }

  private static Map<String, AttributeValue> common(String token, long start) {
    return Map.of(
        TOKEN,
        AttributeValue.fromS(token),
        START,
        JournalTable.number(start),
        JournalTable.SHARD,
        JournalTable.number(Math.floorMod(token.hashCode(), SHARDS)));
  }

  static String tokenOf(Map<String, AttributeValue> item) {
    return item.get(TOKEN).s();
  }

  static long startOf(Map<String, AttributeValue> item) {
    return JournalTable.numberIn(item, START);
  }

  /** Finds the live journal that has a name. */
  Optional<JournalRef> find(String key) {
    return Optional.of(
            table
                .client()
                .getItem(
                    GetItemRequest.builder()
                        .tableName(table.name())
                        .key(JournalTable.key(key, 0))
                        .consistentRead(true)
                        .build())
                .item())
        .filter(item -> !item.isEmpty())
        .map(JournalNames::tokenOf)
        .filter(token -> chain.newest(token).filter(JournalLink::isLive).isPresent())
        .map(token -> new JournalRef(key, token));
  }
}
