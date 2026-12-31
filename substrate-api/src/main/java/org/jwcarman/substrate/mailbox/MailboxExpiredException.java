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
package org.jwcarman.substrate.mailbox;

/**
 * Thrown when an operation such as {@link Mailbox#deliver(Object)} is attempted on a mailbox whose
 * TTL has elapsed or that has been explicitly {@linkplain Mailbox#delete() deleted}.
 *
 * @see Mailbox#deliver(Object)
 */
public class MailboxExpiredException extends RuntimeException {

  private static final long serialVersionUID = 1L;

  /**
   * Construct a new instance for the given mailbox key.
   *
   * @param key the key of the expired or deleted mailbox
   */
  public MailboxExpiredException(String key) {
    super("Mailbox has expired or been deleted: " + key);
  }
}
