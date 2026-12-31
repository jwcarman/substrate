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
package org.jwcarman.substrate.core.journal;

import java.util.Objects;

/**
 * One journal: the key of its name, and the token that tells it from the other journals that have
 * had or will have that name.
 *
 * @param key the backend storage key, as {@link JournalSpi#journalKey} returns it
 * @param token chosen by the backend when the journal was created; empty if the backend can't tell
 *     journals with one key apart
 */
public record JournalRef(String key, String token) {

  /**
   * Creates a reference.
   *
   * @throws NullPointerException if the key or the token is {@code null}
   */
  public JournalRef {
    Objects.requireNonNull(key, "key");
    Objects.requireNonNull(token, "token");
  }

  /**
   * Refers to whatever journal is at a key, for backends that can't tell them apart.
   *
   * @param key the backend storage key
   * @return a reference with an empty token
   */
  public static JournalRef untold(String key) {
    return new JournalRef(key, "");
  }

  /**
   * Returns the key that this journal's notices and shared reader go by, so that a notice about one
   * journal never reaches the subscribers of another with the same name.
   *
   * @return the journal's own notification key
   */
  public String channel() {
    return token.isEmpty() ? key : key + '#' + token;
  }
}
