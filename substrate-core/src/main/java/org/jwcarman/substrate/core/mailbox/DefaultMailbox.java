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
package org.jwcarman.substrate.core.mailbox;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import org.jwcarman.codec.Codec;
import org.jwcarman.substrate.BlockingSubscription;
import org.jwcarman.substrate.Subscriber;
import org.jwcarman.substrate.SubscriberConfig;
import org.jwcarman.substrate.Subscription;
import org.jwcarman.substrate.core.subscription.CallbackPumpSubscription;
import org.jwcarman.substrate.core.subscription.DefaultBlockingSubscription;
import org.jwcarman.substrate.core.subscription.DefaultSubscriberBuilder;
import org.jwcarman.substrate.core.subscription.FeederSupport;
import org.jwcarman.substrate.core.subscription.FeederSupport.StepResult;
import org.jwcarman.substrate.core.subscription.SingleSlotHandoff;
import org.jwcarman.substrate.mailbox.Mailbox;
import org.jwcarman.substrate.mailbox.MailboxExpiredException;
import org.jwcarman.substrate.mailbox.MailboxNotFoundException;

/**
 * Default {@link Mailbox} handle: a single-slot drop box at a key, where each delivery replaces
 * whatever was waiting.
 *
 * @param <T> the type of value delivered to this mailbox
 */
public class DefaultMailbox<T> implements Mailbox<T> {

  private final MailboxContext context;
  private final String key;
  private final Codec<T> codec;
  private final AtomicBoolean connected;

  /**
   * Creates a handle on the mailbox stored at the given key.
   *
   * @param context the shared backend, codec and notifier wiring
   * @param key the backend storage key
   * @param codec encodes and decodes this mailbox's values
   * @param connected whether this handle attached to an existing mailbox rather than creating it
   */
  public DefaultMailbox(MailboxContext context, String key, Codec<T> codec, boolean connected) {
    this.context = context;
    this.key = key;
    this.codec = codec;
    this.connected = new AtomicBoolean(connected);
  }

  private void ensureExists() {
    if (connected.compareAndSet(true, false) && !context.spi().exists(key)) {
      throw new MailboxNotFoundException(key);
    }
  }

  @Override
  public void deliver(T value) {
    ensureExists();
    context.spi().deliver(key, context.transformer().encode(codec.encode(value)));
    context.notifier().notifyMailboxChanged(key);
  }

  @Override
  public void delete() {
    // delete() is idempotent — no existence probe, even for connected handles
    context.spi().delete(key);
    context.notifier().notifyMailboxDeleted(key);
  }

  @Override
  public BlockingSubscription<T> subscribe() {
    ensureExists();
    SingleSlotHandoff<T> handoff = new SingleSlotHandoff<>();
    Runnable canceller = startFeeder(handoff);
    return new DefaultBlockingSubscription<>(handoff, canceller, context.shutdownCoordinator());
  }

  @Override
  public Subscription subscribe(Subscriber<T> subscriber) {
    ensureExists();
    SingleSlotHandoff<T> handoff = new SingleSlotHandoff<>();
    Runnable canceller = startFeeder(handoff);
    var source =
        new DefaultBlockingSubscription<>(handoff, canceller, context.shutdownCoordinator());
    return new CallbackPumpSubscription<>(source, subscriber);
  }

  @Override
  public Subscription subscribeWith(Consumer<SubscriberConfig<T>> customizer) {
    ensureExists();
    return subscribe(DefaultSubscriberBuilder.from(customizer));
  }

  private Runnable startFeeder(SingleSlotHandoff<T> handoff) {
    return FeederSupport.start(
        key,
        context.notifier()::subscribeToMailbox,
        handoff,
        "substrate-mailbox-feeder",
        context.pollInterval(),
        () -> {
          try {
            Optional<byte[]> value = context.spi().get(key);
            if (value.isPresent()) {
              handoff.deliver(codec.decode(context.transformer().decode(value.get())));
              // Mailbox semantics: exactly one delivery, then complete.
              handoff.markCompleted();
              return StepResult.DONE;
            }
            return StepResult.CONTINUE;
          } catch (MailboxExpiredException _) {
            return StepResult.GONE;
          }
        });
  }

  @Override
  public String key() {
    return key;
  }
}
