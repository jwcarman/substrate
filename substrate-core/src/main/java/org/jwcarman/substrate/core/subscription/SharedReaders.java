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

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * The readers of the keys that have subscribers on this node: one for each key, however many
 * subscribers it has. A reader starts with the first subscriber and ends with the last.
 *
 * @param <R> the type of the readers
 * @param <M> the type of their members
 */
public final class SharedReaders<M extends SharedReader.Member, R extends SharedReader<M>> {

  private final ConcurrentMap<String, R> readers = new ConcurrentHashMap<>();
  private final BiFunction<String, SharedReaders<M, R>, R> create;

  /**
   * Creates a registry without any readers.
   *
   * @param create creates the reader of a key, which gives up that key at the registry it is passed
   */
  public SharedReaders(BiFunction<String, SharedReaders<M, R>, R> create) {
    this.create = create;
  }

  /**
   * Joins the reader of a key, starting one if there is none.
   *
   * @param key the backend key
   * @param newMember creates the member for the reader it joins; called with that reader's lock
   *     held
   * @return the member
   */
  public M join(String key, Function<R, M> newMember) {
    AtomicReference<M> joined = new AtomicReference<>();
    R reader =
        readers.compute(
            key,
            (_, current) -> {
              if (current != null && add(current, newMember, joined)) {
                return current;
              }
              R created = create.apply(key, this);
              add(created, newMember, joined);
              return created;
            });
    // Outside compute: starting subscribes to the notifier, which may take a while.
    reader.start();
    return joined.get();
  }

  private boolean add(R reader, Function<R, M> newMember, AtomicReference<M> joined) {
    Optional<M> member = reader.tryAdd(() -> newMember.apply(reader));
    member.ifPresent(joined::set);
    return member.isPresent();
  }

  /**
   * Returns the reader of a key.
   *
   * @param key the backend key
   * @return the reader, or empty if nobody on this node is subscribed
   */
  public Optional<R> find(String key) {
    return Optional.ofNullable(readers.get(key));
  }

  /**
   * Returns how many keys have a reader.
   *
   * @return the number of readers
   */
  public int size() {
    return readers.size();
  }

  void remove(String key, SharedReader<?> reader) {
    readers.remove(key, reader);
  }
}
