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

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.jwcarman.substrate.core.memory.journal.InMemoryJournalSpi;

/** An in-memory journal backend whose reads can be counted, held, and made to fail. */
class ControlledJournalSpi extends InMemoryJournalSpi {

  /** Reads of entries: {@code readAfter} and {@code readLast}. */
  final AtomicInteger reads = new AtomicInteger();

  private volatile Error error;
  private volatile RuntimeException failure;
  private volatile Hold hold;

  /** Holds the next read, after it has looked at the store, until it is released. */
  static final class Hold {
    final CountDownLatch reached = new CountDownLatch(1);
    private final CountDownLatch released = new CountDownLatch(1);

    void release() {
      released.countDown();
    }
  }

  Hold holdNextRead() {
    hold = new Hold();
    return hold;
  }

  void failWith(RuntimeException cause) {
    failure = cause;
  }

  void dieWith(Error cause) {
    error = cause;
  }

  void recover() {
    failure = null;
  }

  @Override
  public List<RawJournalEntry> readAfter(JournalRef journal, String afterId) {
    reads.incrementAndGet();
    failIfAsked();
    try {
      return super.readAfter(journal, afterId);
    } finally {
      holdIfAsked();
    }
  }

  @Override
  public List<RawJournalEntry> readLast(JournalRef journal, int count) {
    reads.incrementAndGet();
    failIfAsked();
    try {
      return super.readLast(journal, count);
    } finally {
      holdIfAsked();
    }
  }

  private void failIfAsked() {
    if (error != null) {
      throw error;
    }
    if (failure != null) {
      throw failure;
    }
  }

  private void holdIfAsked() {
    Hold held = hold;
    if (held != null) {
      hold = null;
      held.reached.countDown();
      try {
        held.released.await();
      } catch (InterruptedException _) {
        Thread.currentThread().interrupt();
      }
    }
  }
}
