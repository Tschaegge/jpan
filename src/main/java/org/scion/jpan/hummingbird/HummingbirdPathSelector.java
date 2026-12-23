// Copyright 2026 ETH Zurich
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package org.scion.jpan.hummingbird;

import java.io.IOException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.scion.jpan.Path;
import org.scion.jpan.PathPolicy;
import org.scion.jpan.ScionRuntimeException;
import org.scion.jpan.ScionService;
import org.scion.jpan.ScionSocketAddress;
import org.scion.jpan.ScionUtil;
import org.scion.jpan.selectors.PathSelector;
import org.scion.jpan.selectors.PathSelectorFactory;
import org.scion.jpan.selectors.PathSelectorWithRefresh;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Selects the best SCION path and adds Hummingbird flyovers to it. It buys them when it is opened
 * and renews them before they expire while the application sends. Use it with {@code
 * ScionDatagramChannel.newBuilder().pathSelectorForConnect(...)}, or with {@link Factory} for
 * {@code send(buffer, address)}.
 */
public class HummingbirdPathSelector extends PathSelectorWithRefresh {

  private static final Logger LOG = LoggerFactory.getLogger(HummingbirdPathSelector.class);

  /**
   * Seconds a reservation starts before it is bought. Routers check that a reservation has started
   * without allowing for clock skew (Appendix A.7), which Section 3.2 bounds at 0.5 s.
   */
  private static final int BACKDATE = 1;

  private final FlyoverBuyer buyer;
  private final int bandwidth;
  private final int duration;
  private final int renewBefore;
  private volatile Path path; // used by write() without the lock
  private volatile boolean sentSinceBought;

  // Only used under the lock of the selector.
  private Path scionPath; // what path was built from
  private Flyover[] flyovers;
  private long expiry; // Unix seconds
  private boolean opened; // open() is done
  private long roundStart; // window start of the purchase being tried
  private int pause = 1; // seconds to wait after the next failure, doubles each time
  private long nextAttemptAt; // Unix seconds
  private Future<?> alarm;

  /**
   * @param service finds the SCION paths
   * @param policy ranks the SCION paths, as for {@link PathSelectorWithRefresh}
   * @param buyer buys the flyovers
   * @param bandwidth in kbit/s, for every AS
   * @param duration length of the reservations in seconds
   * @param renewBefore how many seconds before the reservations expire new ones are bought
   * @throws IllegalArgumentException if duration is over 65535 s or renewBefore is not from 1 to
   *     duration - 2
   */
  public static HummingbirdPathSelector create(
      ScionService service,
      PathPolicy policy,
      FlyoverBuyer buyer,
      int bandwidth,
      int duration,
      int renewBefore) {
    return new HummingbirdPathSelector(service, policy, buyer, bandwidth, duration, renewBefore);
  }

  protected HummingbirdPathSelector(
      ScionService service,
      PathPolicy policy,
      FlyoverBuyer buyer,
      int bandwidth,
      int duration,
      int renewBefore) {
    super(service, policy);
    checkTimes(duration, renewBefore);
    this.buyer = buyer;
    this.bandwidth = bandwidth;
    this.duration = duration;
    this.renewBefore = renewBefore;
  }

  /**
   * The rules for duration and renewBefore of {@link #create}, also checked by {@link
   * Factory#create}.
   */
  private static void checkTimes(int duration, int renewBefore) {
    if (duration > 0xFFFF) { // ResDuration has 16 bits in the flyover hop field (Appendix A.4).
      throw new IllegalArgumentException("duration must be at most 65535 s, not " + duration);
    }
    // Reservations start BACKDATE s before the purchase, so a larger value would renew at once.
    if (renewBefore <= 0 || renewBefore >= duration - BACKDATE) {
      throw new IllegalArgumentException(
          String.format(
              "renewBefore must be from 1 to %d s for %d s reservations, not %d",
              duration - BACKDATE - 1, duration, renewBefore));
    }
  }

  /**
   * Finds the SCION paths to remote and buys flyovers for the best one before it returns. If the
   * purchase fails, the selector sends without flyovers and tries again, as after a failed renewal.
   */
  @Override
  public synchronized void open(ScionSocketAddress remote) {
    try {
      super.open(remote);
    } catch (ScionRuntimeException e) { // The path lookup failed.
      close(); // Otherwise the next open() would throw, because the superclass stays half open.
      throw e;
    }
    opened = true;
    renew(); // Makes the first purchase, so that the first packet already has flyovers.
  }

  /** Returns the time in Unix seconds. The test replaces it. */
  long now() {
    return System.currentTimeMillis() / 1000;
  }

  /** Runs {@link #renew} once after the given number of seconds. Replaces any alarm set before. */
  private void setAlarm(long seconds) {
    if (alarm != null) {
      alarm.cancel(false);
    }
    alarm = addOneTimeTask(this::renew, TimeUnit.SECONDS.toMillis(seconds));
  }

  /** Offers no path while the superclass has none, otherwise runs {@link #renew} now. */
  @Override
  protected void onPathUpdate() {
    if (!opened) {
      return; // during open(), which makes the first purchase itself
    }
    if (super.getPath() == null) {
      path = null; // The reservations stay, in case the route returns.
    } else {
      setAlarm(0);
    }
  }

  /** The channel wrote the first packet with the current Hummingbird path. */
  private void onFirstPacket() {
    if (!sentSinceBought) {
      sentSinceBought = true;
      // Avoids setAlarm(), which needs the lock, so that write() never waits for a purchase.
      addOneTimeTask(this::renew, 0);
    }
  }

  /**
   * Buys reservations when they are about to expire or the superclass changed the route. Then lets
   * the selector's path {@link #follow} the superclass and sets the next alarm.
   */
  private synchronized void renew() {
    if (!isOpen()) {
      return; // closed while this run waited for the lock
    }
    Path current = super.getPath();
    if (current == null) {
      return; // onPathUpdate() wakes us when a path returns.
    }
    long now = now();
    try {
      if (scionPath != null && !sameRoute(current, scionPath)) {
        expiry = 0; // nothing is bought for another route: as in a new selector, buy at once
      }

      if (now >= nextPurchaseAt()) {
        attempt(current, now);
        now = now(); // The purchase took time.
      }

      // After the purchase, not before: until then a route that still works keeps its flyovers.
      follow(current, now);
    } catch (Exception e) {
      // Any exception that leaves this method skips the alarm below, and renew() never runs again.
      LOG.warn("Renewing the Hummingbird reservations failed: {}", e.toString());
    }
    setNextAlarm(now);
  }

  /**
   * Makes the selector's path follow the superclass: on its SCION path, with the flyovers as long
   * as they were bought for that route and have not expired.
   */
  private void follow(Path current, long now) {
    if (scionPath == null || !sameRoute(current, scionPath)) {
      LOG.warn("No Hummingbird reservations for this route yet, sending without them");
      publish(current, new Flyover[0]);
    } else if (now >= expiry && flyovers.length > 0) {
      // Removes expired flyovers, because write() throws once ResStartOffset exceeds 16 bits.
      LOG.warn("Hummingbird reservations expired, sending without them until renewed");
      publish(current, new Flyover[0]);
    } else if (path == null || !current.equals(scionPath)) {
      publish(current, flyovers);
    }
  }

  /** Makes a SCION path with the given flyovers the selector's path. */
  private void publish(Path scion, Flyover[] with) {
    Path next = scion; // HummingbirdRequestPath refuses the empty path of the own AS.
    if (scion.getRawPath().length > 0) {
      next = new HummingbirdRequestPath(scion, with, this::onFirstPacket);
    }
    path = next;
    scionPath = scion;
    flyovers = with;
  }

  /** Returns the earliest purchase time, or Long.MAX_VALUE while waiting for an event. */
  private long nextPurchaseAt() {
    if (scionPath != null && !sentSinceBought) {
      return Long.MAX_VALUE;
    }
    return Math.max(expiry - renewBefore, nextAttemptAt);
  }

  /** Sets the alarm to buy or to remove expired flyovers, whichever is due first. */
  private void setNextAlarm(long now) {
    long next = nextPurchaseAt();
    if (now < expiry) {
      next = Math.min(next, expiry);
    }
    if (next != Long.MAX_VALUE) {
      setAlarm(Math.max(1, next - now));
    }
  }

  /**
   * Tries once to buy for {@code current}. Retries ask for the same window until half of it is
   * over, so that they find what an earlier attempt paid for. The pause doubles, up to one
   * duration.
   */
  private void attempt(Path current, long now) {
    boolean retry = pause > 1 && now - roundStart < duration / 2;
    if (!retry) {
      roundStart = now - BACKDATE;
    }
    try {
      buy(current, roundStart, retry);
      pause = 1;
    } catch (Exception e) {
      LOG.warn("Buying Hummingbird reservations failed, next try in {} s: {}", pause, e.toString());
      nextAttemptAt = now() + pause; // It counts from the failure, not from the start.
      pause = Math.min(2 * pause, duration);
    }
  }

  /**
   * Buys flyovers for {@code current} and switches to them. If nothing is bought, sends without
   * flyovers and asks again when a renewal would be due.
   *
   * @param start the start of the reservations in Unix seconds. It must be in the past, because
   *     ResStartOffset cannot be negative (Appendix A.4).
   * @param lookFirst whether to take what the account already has for the window
   */
  private void buy(Path current, long start, boolean lookFirst) throws IOException {
    Flyover[] bought = buyer.buyPath(current, bandwidth, start, duration, lookFirst);
    long end = expiryOf(bought);
    if (end == Long.MAX_VALUE) {
      // Nothing bought: no AS had a fitting asset, or the destination is in the own AS.
      bought = new Flyover[0]; // none, so that follow() does not report them as expired
      end = start + duration;
    }
    // Clear state before the path is published.
    sentSinceBought = false;
    publish(current, bought);
    expiry = end;
  }

  /** When the first of the flyovers expires. Each AS may round the duration up differently. */
  static long expiryOf(Flyover[] flyovers) {
    long first = Long.MAX_VALUE;
    for (Flyover f : flyovers) {
      if (f != null) {
        first = Math.min(first, f.getStartTime() + f.getDuration());
      }
    }
    return first;
  }

  /** Whether both paths cross the same ASes through the same interfaces. */
  static boolean sameRoute(Path a, Path b) {
    return ScionUtil.toStringPath(a.getMetadata()).equals(ScionUtil.toStringPath(b.getMetadata()));
  }

  /** Forgets the path, so that {@link #getPath()} returns null afterwards. */
  @Override
  public synchronized void close() {
    super.close();
    path = null;
    scionPath = null;
    flyovers = null;
    pause = 1;
    nextAttemptAt = 0;
    expiry = 0;
    opened = false;
  }

  @Override
  public Path getPath() {
    return path;
  }

  /**
   * Makes the selectors for {@code send(buffer, address)}, with {@code
   * ScionDatagramChannel.newBuilder().pathSelectorsForSend(Factory.create(...))}. The channel keeps
   * one selector per IP address and port, each with its own purchases. The first send to an address
   * waits for its purchase.
   */
  public static class Factory extends PathSelectorFactory.AbstractPathSelectorFactory {

    private final FlyoverBuyer buyer;
    private final int bandwidth;
    private final int duration;
    private final int renewBefore;

    protected Factory(
        PathPolicy policy, FlyoverBuyer buyer, int bandwidth, int duration, int renewBefore) {
      super(policy);
      this.buyer = buyer;
      this.bandwidth = bandwidth;
      this.duration = duration;
      this.renewBefore = renewBefore;
    }

    /**
     * The parameters are those of {@link HummingbirdPathSelector#create}, without the service,
     * which the channel passes to each selector.
     *
     * @throws IllegalArgumentException as {@link HummingbirdPathSelector#create}, already here
     *     rather than on the first send
     */
    public static PathSelectorFactory create(
        PathPolicy policy, FlyoverBuyer buyer, int bandwidth, int duration, int renewBefore) {
      checkTimes(duration, renewBefore);
      return new Factory(policy, buyer, bandwidth, duration, renewBefore);
    }

    @Override
    public PathSelector createPathSelector(ScionService service) {
      return HummingbirdPathSelector.create(
          service, getDefaultPolicy(), buyer, bandwidth, duration, renewBefore);
    }
  }
}
