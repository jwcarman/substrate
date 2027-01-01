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
package org.jwcarman.substrate.hazelcast.journal;

import java.io.Serializable;
import java.util.Arrays;

/**
 * An entry as a {@link StoredJournal} holds it.
 *
 * @param id its ID
 * @param request tells the append that stored it from all others
 * @param time when it was stored, in milliseconds
 * @param expires from when on it isn't read any more, in milliseconds
 * @param data what the application appended
 */
record StoredEntry(long id, long request, long time, long expires, byte[] data)
    implements Serializable {

  private static final long serialVersionUID = 1L;

  boolean isReadable(long now) {
    return now < expires;
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof StoredEntry that
        && id == that.id
        && request == that.request
        && time == that.time
        && expires == that.expires
        && Arrays.equals(data, that.data);
  }

  @Override
  public int hashCode() {
    return Long.hashCode(id);
  }

  /** Says how long the entry is, not what is in it. */
  @Override
  public String toString() {
    return "StoredEntry[id=%d, request=%d, time=%d, expires=%d, data=%d bytes]"
        .formatted(id, request, time, expires, data.length);
  }
}
