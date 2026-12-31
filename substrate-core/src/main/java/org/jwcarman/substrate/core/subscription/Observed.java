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

/**
 * What one read of a key found.
 *
 * @param <S> the type of the state, as the backend holds it
 */
public sealed interface Observed<S> {

  /**
   * There is a state, and it may be followed by others.
   *
   * @param state the state
   * @param <S> its type
   */
  record Current<S>(S state) implements Observed<S> {}

  /**
   * The key exists, but has no state yet, such as a mailbox that nothing was delivered to.
   *
   * @param <S> the type of the state
   */
  record Nothing<S>() implements Observed<S> {}

  /**
   * There is a state, and no other will follow.
   *
   * @param state the state
   * @param <S> its type
   */
  record Last<S>(S state) implements Observed<S> {}

  /**
   * There is nothing at the key: it has expired, or was deleted.
   *
   * @param <S> the type of the state
   */
  record Gone<S>() implements Observed<S> {}
}
