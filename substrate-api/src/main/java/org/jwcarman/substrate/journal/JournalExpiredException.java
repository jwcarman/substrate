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
package org.jwcarman.substrate.journal;

/**
 * Thrown when an operation targets a {@link Journal} that has expired due to inactivity or
 * post-completion retention TTL elapsing, or that has been explicitly {@linkplain Journal#delete()
 * deleted}.
 *
 * @see Journal
 */
public class JournalExpiredException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  /**
   * Creates an exception indicating the journal with the given backend key has expired or been
   * deleted.
   *
   * @param key the backend key of the expired or deleted journal
   */
  public JournalExpiredException(String key) {
    super("Journal has expired or been deleted: " + key);
  }
}
