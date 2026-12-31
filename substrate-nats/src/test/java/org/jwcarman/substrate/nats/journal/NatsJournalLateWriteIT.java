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
package org.jwcarman.substrate.nats.journal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.awaitility.Awaitility.await;

import io.nats.client.Connection;
import io.nats.client.Nats;
import io.nats.client.Options;
import io.nats.client.impl.SocketDataPort;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayNameGeneration;
import org.junit.jupiter.api.DisplayNameGenerator.ReplaceUnderscores;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.jwcarman.substrate.core.journal.JournalRef;
import org.jwcarman.substrate.journal.JournalExpiredException;
import org.jwcarman.substrate.nats.AbstractNatsIT;
import org.jwcarman.substrate.nats.NatsTestContainer;

/** A write that reaches NATS only after its journal has expired, because the network held it up. */
@DisplayNameGeneration(ReplaceUnderscores.class)
class NatsJournalLateWriteIT extends AbstractNatsIT {

  private static final Duration LONG = Duration.ofHours(1);
  private static final Duration INACTIVITY = Duration.ofMillis(1_500);
  private static final String STREAM = "late";

  private final String key = "late-" + UUID.randomUUID();
  private final NatsJournalSpi other = node(connection);
  private final JournalStream stream =
      new JournalStream(connection, STREAM, 100_000, Duration.ofSeconds(2), 100);
  private Connection slowConnection;

  enum Write {
    ENTRY {
      @Override
      void to(NatsJournalSpi node, JournalRef journal) {
        node.append(journal, new byte[] {2}, LONG);
      }
    },
    COMPLETED {
      @Override
      void to(NatsJournalSpi node, JournalRef journal) {
        node.complete(journal, LONG);
      }
    };

    abstract void to(NatsJournalSpi node, JournalRef journal);
  }

  @AfterEach
  void disconnect() throws InterruptedException {
    slowConnection.close();
  }

  @ParameterizedTest
  @EnumSource
  void it_does_not_revive_the_journal(Write write) throws Exception {
    NatsJournalSpi slow = slowNode(Duration.ofMillis(300));
    JournalRef journal = slow.create(key, INACTIVITY);
    slow.append(journal, new byte[] {1}, LONG);
    long before = lastSequence();

    HoldingDataPort.holdFrom(write);
    assertThatExceptionOfType(UncheckedIOException.class).isThrownBy(() -> write.to(slow, journal));
    await().until(() -> other.find(key).isEmpty());
    HoldingDataPort.release();
    await().until(() -> lastSequence() > before);

    assertThat(other.find(key)).isEmpty();
    assertThatExceptionOfType(JournalExpiredException.class)
        .isThrownBy(() -> other.readLast(journal, 10));
    JournalRef next = other.create(key, LONG);
    assertThat(other.readLast(next, 10)).isEmpty();
  }

  @ParameterizedTest
  @EnumSource
  void it_fails_if_the_writer_still_waits(Write write) throws Exception {
    NatsJournalSpi slow = slowNode(Duration.ofSeconds(10));
    JournalRef journal = slow.create(key, INACTIVITY);
    slow.append(journal, new byte[] {1}, LONG);

    HoldingDataPort.holdFrom(write);
    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      Future<?> waiting = executor.submit(() -> write.to(slow, journal));
      await().until(() -> other.find(key).isEmpty());
      HoldingDataPort.release();

      assertThatExceptionOfType(ExecutionException.class)
          .isThrownBy(waiting::get)
          .withCauseInstanceOf(JournalExpiredException.class);
    }
    assertThatExceptionOfType(JournalExpiredException.class)
        .isThrownBy(() -> slow.append(journal, new byte[] {3}, LONG));
  }

  @Test
  void one_that_is_only_slow_is_kept() throws Exception {
    NatsJournalSpi slow = slowNode(Duration.ofSeconds(10));
    JournalRef journal = slow.create(key, Duration.ofSeconds(30));

    HoldingDataPort.holdFrom(Write.ENTRY);
    try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
      Future<String> waiting = executor.submit(() -> slow.append(journal, new byte[] {1}, LONG));
      await().pollDelay(Duration.ofMillis(500)).until(() -> true);
      HoldingDataPort.release();

      assertThat(other.readLast(journal, 10)).hasSizeLessThanOrEqualTo(1);
      assertThat(waiting.get()).isEqualTo(other.readLast(journal, 10).getFirst().id());
    }
  }

  private long lastSequence() {
    return stream.last(key).map(StoredMessage::sequence).orElse(0L);
  }

  private NatsJournalSpi slowNode(Duration timeout) throws Exception {
    slowConnection =
        Nats.connect(
            Options.builder()
                .server(NatsTestContainer.INSTANCE.url())
                .connectionTimeout(timeout)
                .dataPortType(HoldingDataPort.class.getName())
                .build());
    return node(slowConnection);
  }

  private static NatsJournalSpi node(Connection connection) {
    return new NatsJournalSpi(connection, "late:", STREAM, 100_000, Duration.ofSeconds(2), 100);
  }

  /** Keeps back what is sent, from a certain message on, until it is released. */
  public static class HoldingDataPort extends SocketDataPort {

    private static final AtomicReference<String> HOLD_FROM = new AtomicReference<>();
    private static final AtomicReference<HoldingDataPort> HOLDING = new AtomicReference<>();

    private byte[] held = {};

    static void holdFrom(Write write) {
      HOLD_FROM.set("Substrate-Kind:" + write.name().toLowerCase());
    }

    static void release() throws IOException {
      HOLDING.getAndSet(null).sendHeld();
    }

    @Override
    public synchronized void write(byte[] src, int toWrite) throws IOException {
      String from = HOLD_FROM.get();
      if (from != null && new String(src, 0, toWrite, StandardCharsets.ISO_8859_1).contains(from)) {
        HOLD_FROM.set(null);
        HOLDING.set(this);
      }
      if (HOLDING.get() == this) {
        int length = held.length;
        held = Arrays.copyOf(held, length + toWrite);
        System.arraycopy(src, 0, held, length, toWrite);
      } else {
        super.write(src, toWrite);
      }
    }

    private synchronized void sendHeld() throws IOException {
      super.write(held, held.length);
      held = new byte[0];
    }
  }
}
