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

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jwcarman.substrate.core.notifier.Notification;
import org.jwcarman.substrate.core.notifier.NotifierSubscription;

/**
 * Reads one key of a backend for all of its subscribers on this node: on a thread of its own, on
 * every notification and otherwise once every poll interval. This class knows when to read, who is
 * a member, how each of them ends, and what to do while the backend fails. Subclasses know what to
 * read and how members get it.
 *
 * <p>Two rules keep subscribers from being told of an end that isn't theirs, such as that of
 * something which was deleted and created again:
 *
 * <ul>
 *   <li>A reader gives up its key before it ends anybody. Whoever joins after that gets a new one.
 *   <li>What a pass over the backend finds applies only to the members that joined before the pass
 *       began. The others are {@link Member#giveUp() given up}, and join again.
 * </ul>
 *
 * <p>No backend, notifier, registry or handoff is called while the lock is held. Methods whose name
 * ends in {@code Locked} are called with the lock held, and must not call any of those either.
 *
 * @param <M> what this reader knows about each subscriber
 */
public abstract class SharedReader<M extends SharedReader.Member> {

  private final Log log = LogFactory.getLog(getClass());

  private final String kind;
  private final String key;
  private final ReaderTimings timings;
  private final SharedReaders<?, ?> registry;
  private final BiFunction<String, Consumer<Notification>, NotifierSubscription> subscribeFn;

  private final Lock lock = new ReentrantLock();
  private final Condition work = lock.newCondition();

  /** Opens once this reader is subscribed to the notifier, or has failed to. */
  private final CountDownLatch registered = new CountDownLatch(1);

  // All guarded by lock.
  private final Set<M> members = new LinkedHashSet<>();
  private final Outage outage;
  private NotifierSubscription subscription;
  private boolean started;
  private boolean closed;
  private boolean deleted;
  private boolean noticed;
  private boolean readNow;
  private long nextReadAt;
  private long passes;

  /**
   * Creates a reader that hasn't started.
   *
   * @param kind what it reads, such as {@code "journal"}, for the thread's name and the log
   * @param key the backend key
   * @param timings how long to wait for what
   * @param registry where this reader gives up its key
   * @param subscribeFn subscribes to the notifications of a key
   */
  protected SharedReader(
      String kind,
      String key,
      ReaderTimings timings,
      SharedReaders<?, ?> registry,
      BiFunction<String, Consumer<Notification>, NotifierSubscription> subscribeFn) {
    this.kind = kind;
    this.key = key;
    this.timings = timings;
    this.registry = registry;
    this.subscribeFn = subscribeFn;
    this.outage = new Outage(timings.errorAfter());
  }

  /** One subscriber's place at the reader. */
  public abstract static class Member {

    private final SharedReader<?> reader;
    private final Handoff<?> handoff;
    private final long joinedAt;
    private final long registeredAtNanos;

    /**
     * Creates a member that joins now.
     *
     * @param reader the reader it joins, whose lock is held
     * @param handoff where the subscription's end goes
     * @param registeredAtNanos since when the subscriber has been waiting
     */
    protected Member(SharedReader<?> reader, Handoff<?> handoff, long registeredAtNanos) {
      this.reader = reader;
      this.handoff = handoff;
      this.joinedAt = reader.passes;
      this.registeredAtNanos = registeredAtNanos;
    }

    /** Sends the subscriber to the key's next reader. This one has ended without a word on it. */
    protected abstract void giveUp();

    /** Called once the subscription has its end. */
    protected void onEndedLocked() {
      // nothing to do for a member that nobody waits on
    }

    /**
     * Called after the subscription has its end, without the lock. Nothing else makes a member
     * leave then: whoever has no thread of its own to do so has to {@link #leave} here, or the
     * reader and its notifier subscription are never let go.
     */
    protected void onEnded() {
      // nothing to do for a member that leaves by itself
    }

    /** Leaves the reader, which ends with its last member. May be called more than once. */
    public final void leave() {
      reader.remove(this);
    }

    final void end(Consumer<Handoff<?>> how) {
      how.accept(handoff);
      reader.whileLocked(this::onEndedLocked);
      onEnded();
    }
  }

  /**
   * Returns whether there is something to read for yet.
   *
   * @return {@code false} to have the reader wait without a limit
   */
  protected abstract boolean isReadyLocked();

  /**
   * Returns how long until {@link #upkeepLocked} has something to do.
   *
   * @param nowNanos the current time
   * @return the time in nanoseconds, or empty if there is no upkeep
   */
  protected OptionalLong nanosUntilUpkeepLocked(long nowNanos) {
    return OptionalLong.empty();
  }

  /**
   * Does what has to be done between reads.
   *
   * @param nowNanos the current time
   */
  protected void upkeepLocked(long nowNanos) {
    // nothing by default
  }

  /**
   * Called when a pass is about to begin.
   *
   * @param noticed whether a notification led to it
   */
  protected void onPassLocked(boolean noticed) {
    // nothing by default
  }

  /** Called after a pass that succeeded and leaves the reader open. */
  protected void onSuccessLocked() {
    // nothing by default
  }

  /**
   * Reads the backend and passes on what is new. An exception counts as a failure of the backend.
   *
   * @param pass the number of this pass, for {@link #expire}, {@link #giveUpOnLate} and {@link
   *     #early}
   * @return whether to go on; if not, the reader must have given up its key
   * @throws InterruptedException if the reader's thread is interrupted
   */
  protected abstract boolean read(long pass) throws InterruptedException;

  /**
   * Runs an action while holding the lock.
   *
   * @param action what to run
   * @param <T> the type of its result
   * @return its result
   */
  protected final <T> T locked(Supplier<T> action) {
    lock.lock();
    try {
      return action.get();
    } finally {
      lock.unlock();
    }
  }

  /**
   * Runs an action while holding the lock.
   *
   * @param action what to run
   */
  protected final void whileLocked(Runnable action) {
    lock.lock();
    try {
      action.run();
    } finally {
      lock.unlock();
    }
  }

  /**
   * Returns the lock, for members that wait.
   *
   * @return the lock that guards this reader
   */
  protected final Lock lock() {
    return lock;
  }

  /**
   * Returns the key.
   *
   * @return the backend key
   */
  protected final String key() {
    return key;
  }

  /**
   * Returns whether this reader has given up its key.
   *
   * @return {@code true} if nobody can join any more
   */
  protected final boolean isClosedLocked() {
    return closed;
  }

  /** Asks for a pass, as a notification does: not before an outage's next try. */
  protected final void noticeLocked() {
    noticed = true;
    work.signal();
  }

  /** Asks for a pass at once, whatever happened before. */
  protected final void readNowLocked() {
    readNow = true;
    work.signal();
  }

  /**
   * Returns everybody.
   *
   * @return the members, in the order in which they joined
   */
  protected final Set<M> membersLocked() {
    return members;
  }

  /**
   * Adds a member, unless this reader has given up its key.
   *
   * @param create creates the member; called with the lock held
   * @return the member, or empty if the reader is closed
   */
  final Optional<M> tryAdd(Supplier<M> create) {
    return locked(() -> {
      if (closed) {
        return Optional.empty();
      }
      M member = create.get();
      members.add(member);
      if (outage.isOngoing()) {
        readNowLocked();
      }
      return Optional.of(member);
    });
  }

  /**
   * Subscribes to the notifier and starts reading. Only the first call does that; any other returns
   * once the reader is subscribed, so that what is announced from then on is noticed.
   */
  final void start() {
    boolean first =
        locked(() -> {
          boolean wasStarted = started;
          started = true;
          return !wasStarted;
        });
    if (!first) {
      awaitRegistration();
      return;
    }
    try {
      // Before the thread starts: what is announced from here on is noticed, and what was written
      // before is found by the first pass.
      subscribe(subscribeFn.apply(key, this::onNotification));
    } catch (RuntimeException e) {
      fail(e);
      return;
    } finally {
      registered.countDown();
    }
    Thread.ofVirtual()
        .name("substrate-" + kind + "-reader")
        .uncaughtExceptionHandler((_, e) -> fail(e))
        .start(this::readUntilTheEnd);
  }

  private void awaitRegistration() {
    try {
      registered.await();
    } catch (InterruptedException _) {
      // The caller finds out by its flag. All it may miss is a deletion at this very moment.
      Thread.currentThread().interrupt();
    }
  }

  private void subscribe(NotifierSubscription created) {
    boolean abandoned =
        locked(() -> {
          subscription = created;
          return members.isEmpty();
        });
    if (abandoned) {
      cancelSubscription();
    }
  }

  private void onNotification(Notification notification) {
    if (notification instanceof Notification.Deleted) {
      onDeleted();
    } else {
      whileLocked(this::noticeLocked);
    }
  }

  private void onDeleted() {
    close();
    everybody().forEach(member -> member.end(Handoff::markDeleted));
    // Last, so that a reader waiting for this doesn't end anybody in its own way first.
    whileLocked(() -> {
      deleted = true;
      work.signal();
    });
  }

  private void readUntilTheEnd() {
    try {
      boolean open = true;
      while (open && awaitWork()) {
        long pass = locked(() -> ++passes);
        open = tryToRead(pass);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      fail(e);
    }
  }

  /** Waits until it is time to read, and returns false once there is nobody left to read for. */
  private boolean awaitWork() throws InterruptedException {
    lock.lockInterruptibly();
    try {
      while (!closed) {
        long now = System.nanoTime();
        if (!isReadyLocked()) {
          work.await();
        } else if (isReadDueLocked(now)) {
          onPassLocked(noticed);
          noticed = false;
          readNow = false;
          return true;
        } else {
          long untilRead = nextReadAt - now;
          long pause = Math.min(untilRead, nanosUntilUpkeepLocked(now).orElse(untilRead));
          if (work.awaitNanos(pause) <= 0) {
            upkeepLocked(System.nanoTime());
          }
        }
      }
      return false;
    } finally {
      lock.unlock();
    }
  }

  private boolean isReadDueLocked(long now) {
    // A notice doesn't cut a pause between failed reads short: a busy key would leave none.
    return readNow || (noticed && !outage.isOngoing()) || nextReadAt - now <= 0;
  }

  private boolean tryToRead(long pass) throws InterruptedException {
    try {
      if (!read(pass)) {
        return false;
      }
      whileLocked(() -> {
        outage.succeeded();
        onSuccessLocked();
        nextReadAt = System.nanoTime() + timings.pollInterval().toNanos();
      });
      return true;
    } catch (RuntimeException e) {
      return retry(pass, e);
    }
  }

  /**
   * Ends everybody whose key is gone: with {@code Deleted} if the notice of a deletion comes in
   * time, and with {@code Expired} otherwise.
   *
   * @param pass the pass that found nothing at the key
   * @throws InterruptedException if the reader's thread is interrupted
   */
  protected final void expire(long pass) throws InterruptedException {
    close();
    giveUpOnLate(pass);
    awaitDeletionNotice();
    // If the notice came, everybody has ended already, and this changes nothing.
    early(pass).forEach(member -> member.end(Handoff::markExpired));
  }

  /** Returns early once everybody has left. */
  private void awaitDeletionNotice() throws InterruptedException {
    long left = timings.deletionWait().toNanos();
    lock.lockInterruptibly();
    try {
      while (!deleted && !members.isEmpty() && left > 0) {
        left = work.awaitNanos(left);
      }
    } finally {
      lock.unlock();
    }
  }

  /** Ends whoever has waited too long for a read to succeed, and returns whether to go on. */
  private boolean retry(long pass, RuntimeException cause) {
    List<M> outOfPatience = new ArrayList<>();
    boolean first = locked(() -> !outage.isOngoing());
    boolean nobodyLeft =
        locked(() -> {
          long now = System.nanoTime();
          nextReadAt = now + outage.failed(now).toNanos();
          members.stream()
              .filter(member -> joinedAt(member) < pass)
              .filter(member -> outage.isTooLongFor(registeredAtNanos(member), now))
              .forEach(outOfPatience::add);
          outOfPatience.forEach(members::remove);
          if (members.isEmpty()) {
            closed = true;
          }
          return members.isEmpty();
        });
    if (first) {
      log.warn("Reading " + kind + " '" + key + "' failed; trying again", cause);
    }
    if (nobodyLeft) {
      release();
    }
    outOfPatience.forEach(member -> member.end(handoff -> handoff.error(cause)));
    return !nobodyLeft;
  }

  /** Ends everybody after something that no retry can mend. */
  private void fail(Throwable cause) {
    log.error("The reader of " + kind + " '" + key + "' failed", cause);
    close();
    everybody().forEach(member -> member.end(handoff -> handoff.error(cause)));
  }

  /** Gives up the key. The members stay until they leave, and with them the notifier's notices. */
  protected final void close() {
    closeIf(() -> true);
  }

  /**
   * Gives up the key if a condition holds or it has been given up already.
   *
   * @param conditionLocked the condition; called with the lock held
   * @return whether the reader is closed now
   */
  protected final boolean closeIf(BooleanSupplier conditionLocked) {
    boolean closes =
        locked(() -> {
          closed = closed || conditionLocked.getAsBoolean();
          work.signal();
          return closed;
        });
    if (closes) {
      registry.remove(key, this);
    }
    return closes;
  }

  private void remove(Member member) {
    boolean last =
        locked(() -> {
          boolean emptied = members.remove(member) && members.isEmpty();
          if (emptied) {
            closed = true;
            work.signal();
          }
          return emptied;
        });
    if (last) {
      release();
    }
  }

  /** Lets go of everything outside this reader, once its last member is gone. */
  private void release() {
    registry.remove(key, this);
    cancelSubscription();
  }

  private void cancelSubscription() {
    NotifierSubscription open =
        locked(() -> {
          NotifierSubscription current = subscription;
          subscription = null;
          return current;
        });
    if (open != null) {
      open.cancel();
    }
  }

  private List<M> everybody() {
    return locked(() -> List.copyOf(members));
  }

  /**
   * Returns the members that joined before a pass began, to whom its result applies.
   *
   * @param pass the pass
   * @return those members
   */
  protected final List<M> early(long pass) {
    return everybody().stream().filter(member -> joinedAt(member) < pass).toList();
  }

  /**
   * Gives up the members that joined after a pass began. To be called once the key is given up.
   *
   * @param pass the pass
   */
  protected final void giveUpOnLate(long pass) {
    everybody().stream().filter(member -> joinedAt(member) >= pass).forEach(Member::giveUp);
  }

  private static long joinedAt(Member member) {
    return member.joinedAt;
  }

  private static long registeredAtNanos(Member member) {
    return member.registeredAtNanos;
  }
}
