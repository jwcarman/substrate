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
import java.util.concurrent.ThreadLocalRandom;

/**
 * Tells an append from all others, in case Hazelcast sends it twice. A writer has one append under
 * way at a time, so a journal only has to know the last one of each writer.
 *
 * @param writer made up at random
 * @param number different for each append of the writer
 */
record AppendId(long writer, long number) implements Serializable {

  private static final long serialVersionUID = 1L;

  static AppendId ofNewWriter() {
    return new AppendId(ThreadLocalRandom.current().nextLong(), 0);
  }

  AppendId next() {
    return new AppendId(writer, number + 1);
  }
}
