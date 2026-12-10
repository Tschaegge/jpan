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
import java.io.UncheckedIOException;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.scion.jpan.Path;
import org.scion.jpan.PathMetadata;
import org.scion.jpan.PathPolicy;
import org.scion.jpan.ScionService;
import org.scion.jpan.ScionSocketAddress;
import org.scion.jpan.selectors.PathSelector;
import org.scion.jpan.selectors.PathSelectorFactory;
import org.scion.jpan.selectors.PathSelectorWithRefresh;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * A path selector that sends with Hummingbird reservations. When the channel connects, it buys a
 * flyover for every AS of the best SCION path in one purchase, and then returns that path as a
 * {@link HummingbirdRequestPath} for every packet. Shortly before the reservations expire, it buys
 * new ones and switches to them. When the superclass picks another SCION path, it buys for it if
 * the route changed, and keeps the flyovers otherwise. Use it with {@code
 * ScionDatagramChannel.newBuilder().pathSelectorForConnect(...)}, or through {@link Factory} for
 * {@code send(buffer, address)} without connect.
 *
 * <p>Purchases run on the selector timer, which all path selectors of the JVM share: while one
 * purchase waits for the marketplace, no other selector refreshes its paths.
 */
public class HummingbirdPathSelector extends PathSelectorWithRefresh {

  private static final Logger LOG = LoggerFactory.getLogger(HummingbirdPathSelector.class);

  /** Seconds a reservation starts before it is bought, see {@link #open}. */
  private static final int BACKDATE = 10;

  /** Failed attempts of one purchase before the timer pauses it, see {@link #attempt}. */
  private static final int MAX_ATTEMPTS = 5;

  private final FlyoverBuyer buyer;
  private final int bandwidth;
  private final int duration;
  private final int renewBefore;
  // Written by open() and the timer, read by every write() of the channel.
  private volatile Path path;
  private volatile boolean sentSinceBought; // set by the first packet written with path
  // The fields from here to nextAttemptAt are only used under the lock of the selector.
  // What path was built from, to rebuild it when the SCION path gets new bytes for the same route.
  private Path scionPath;
  private Flyover[] flyovers;
  // When the first of the bought reservations expires, in Unix seconds. It stays when renew()
  // removes them from path, so that a purchase remains due.
  private long expiry;
  private boolean opened; // open() is done, so the timer may buy
  // The purchase the timer is trying to make, only used under the lock of renew() and close().
  private long roundStart; // the start of every attempt, so that all ask for one window; 0: none
  private int attempts; // failed attempts of this purchase
  private long nextAttemptAt; // Unix seconds, no attempt before
  // The next run of renew(). It has a lock of its own, so that getPath() never waits for a
  // purchase.
  private final Object alarmLock = new Object();
  private Future<?> alarm;

  /**
   * @param service finds the SCION paths
   * @param policy ranks the SCION paths, as for {@link PathSelectorWithRefresh}
   * @param buyer buys the flyovers
   * @param bandwidth in kbit/s, for every AS
   * @param duration length of the reservations in seconds
   * @param renewBefore how many seconds before the reservations expire new ones are bought
   * @throws IllegalArgumentException unless 0 &lt; renewBefore &lt; duration - 10: a reservation
   *     starts 10 s before it is bought, so a larger value would renew it right away again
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
    checkRenewBefore(duration, renewBefore);
    this.buyer = buyer;
    this.bandwidth = bandwidth;
    this.duration = duration;
    this.renewBefore = renewBefore;
  }

  /** The rule for renewBefore of {@link #create}, also checked by {@link Factory#create}. */
  private static void checkRenewBefore(int duration, int renewBefore) {
    if (renewBefore <= 0 || renewBefore >= duration - BACKDATE) {
      throw new IllegalArgumentException(
          String.format(
              "renewBefore must be between 0 and %d s for %d s reservations, not %d",
              duration - BACKDATE, duration, renewBefore));
    }
  }

  /**
   * Finds the SCION paths to remote and buys flyovers for the best one. A destination in the own AS
   * needs none, since no border router is on the way.
   *
   * @throws java.io.UncheckedIOException if the purchase fails; the selector is closed again, as
   *     for any other exception
   */
  @Override
  public synchronized void open(ScionSocketAddress remote) {
    super.open(remote);
    try {
      // Not getPath(): that is the Hummingbird path.
      buy(super.getPath(), System.currentTimeMillis() / 1000 - BACKDATE, false);
    } catch (IOException e) {
      close();
      throw new UncheckedIOException(e);
    } catch (RuntimeException e) {
      close();
      throw e;
    }
    opened = true;
    // Nothing to do until the reservations run low.
    setAlarm(expiry - renewBefore - System.currentTimeMillis() / 1000);
  }

  /**
   * Lets {@link #renew} run once on the selector's timer, in the given number of seconds. The
   * selector has only this one alarm: an alarm that was set before is dropped.
   */
  private void setAlarm(long seconds) {
    synchronized (alarmLock) {
      if (alarm != null) {
        alarm.cancel(false);
      }
      // toMillis() stops at Long.MAX_VALUE instead of overflowing: without flyovers, expiry is
      // Long.MAX_VALUE.
      alarm = addOneTimeTask(this::renew, TimeUnit.SECONDS.toMillis(seconds));
    }
  }

  /**
   * The superclass selected its path, which may be another one, or the first one after an open()
   * without a path: {@link #renew} looks at it now.
   */
  @Override
  protected void onPathUpdate() {
    if (opened) { // not during open(), which makes the first purchase itself
      setAlarm(0);
    }
  }

  /** The channel wrote the first packet with the current Hummingbird path. */
  private void onFirstPacket() {
    if (!sentSinceBought) {
      sentSinceBought = true;
      setAlarm(0); // renew() may be waiting for it to buy again
    }
  }

  /**
   * Runs on the selector's timer when there may be something to do, and then sets the alarm for its
   * next run itself. If the selector's SCION path changed, it either keeps the flyovers (same
   * route, new bytes) or buys new ones (new route). Once the reservations expire in less than
   * renewBefore seconds, it buys new ones. It only buys if a packet was written since the last
   * purchase, which the Hummingbird path reports with its first one: an idle selector lets its
   * reservations expire and buys again with the next packet. Looking at the path with {@link
   * #getPath()} does not count. Without a Hummingbird path yet, as after an open() without a SCION
   * path, it buys as soon as a SCION path appears, as open() would have. A failed purchase keeps
   * the old path, and {@link #attempt} decides when to try again. Flyovers that have expired are
   * removed from the path.
   */
  private synchronized void renew() {
    if (!isOpen()) {
      return; // closed while this run waited for the lock
    }
    long now = System.currentTimeMillis() / 1000;
    boolean due = now >= expiry - renewBefore;
    Path current = null;
    try {
      current = super.getPath(); // refreshed by the superclass timer
      if (current != null && scionPath != null && !current.equals(scionPath)) {
        if (sameRoute(current, scionPath)) {
          // Ak covers the interfaces and the window, not the SCION hop fields: no purchase.
          path = new HummingbirdRequestPath(current, flyovers, this::onFirstPacket);
          scionPath = current;
        } else {
          due = true; // another route needs flyovers of its own
        }
      }
      if (due && wanted(current) && now >= nextAttemptAt) {
        if (attempt(current, now)) {
          due = false;
        }
      }
      if (path != null && now >= expiry && flyovers.length > 0) {
        // Expired flyovers only get the packets demoted, and about 18 h after their start
        // ResStartOffset no longer fits its 16 bits (Appendix A.4): send without them.
        LOG.warn("Hummingbird reservations expired, sending without them until renewed");
        flyovers = new Flyover[0];
        path = new HummingbirdRequestPath(scionPath, flyovers, this::onFirstPacket);
      }
    } catch (Exception e) {
      // Not only IOException: any exception that leaves this method skips the alarm below, and
      // renew() never runs again.
      LOG.warn("Renewing the Hummingbird reservations failed: {}", e.toString());
    }
    setNextAlarm(now, due, current);
  }

  /**
   * Sets the alarm for the next run of {@link #renew}.
   *
   * @param due whether a purchase is still due
   * @param current the SCION path of the superclass, null if there is none
   */
  private void setNextAlarm(long now, boolean due, Path current) {
    if (!due) {
      setAlarm(expiry - renewBefore - now); // nothing to do until the reservations run low
    } else if (wanted(current)) {
      // The purchase failed or pauses. Run again for the next attempt, at least a second from now
      // so that it can never run in a loop, but not later than the flyovers expire.
      long next = Math.max(now + 1, nextAttemptAt);
      if (now < expiry) {
        next = Math.min(next, expiry);
      }
      setAlarm(next - now);
    } else if (now < expiry) {
      setAlarm(expiry - now); // nothing to buy, but the flyovers are removed when they expire
    }
    // Otherwise a purchase is due, but the application has not sent since the last one and the
    // path has no flyovers left: no alarm until the next packet sets it.
  }

  /**
   * Returns whether to buy for {@code current}: there is a SCION path, and the application sends or
   * has no Hummingbird path yet to send with.
   */
  private boolean wanted(Path current) {
    return current != null && (sentSinceBought || path == null);
  }

  /**
   * One attempt of the purchase the timer is trying to make. Every attempt of it asks for the same
   * window, from the start of its first attempt, so that a retry finds what a failed attempt may
   * have paid for without the answer arriving.
   *
   * @return false if the purchase failed
   */
  private boolean attempt(Path current, long now) {
    if (roundStart == 0) {
      roundStart = now - BACKDATE;
    }
    try {
      // The first attempt of a window cannot find anything.
      buy(current, roundStart, attempts > 0);
      roundStart = 0;
      attempts = 0;
      nextAttemptAt = 0;
      return true;
    } catch (Exception e) {
      attempts++;
      if (attempts >= MAX_ATTEMPTS) {
        nextAttemptAt = now + duration;
        roundStart = 0;
        attempts = 0;
        LOG.error("Maximum Number of tries exceeded");
      } else {
        nextAttemptAt = now + (1L << (attempts - 1));
      }
      return false;
    }
  }

  /**
   * Buys flyovers for a SCION path and switches to them. Does nothing while there is no path to the
   * destination; the channel then reports it on write().
   *
   * @param current the SCION path of the superclass, null if there is none
   * @param start of the reservations in Unix seconds, in the past: the packet carries the offset
   *     from start to its BaseTimestamp unsigned, so a future start wraps it, and the routers
   *     derive a different Ak and drop every packet
   * @param lookFirst whether to take what this account already has for the window, see {@link
   *     FlyoverBuyer}
   */
  private void buy(Path current, long start, boolean lookFirst) throws IOException {
    if (current == null) {
      return;
    }
    // For a destination in the own AS this is an empty array, without a call to the marketplace.
    // Then expiryOf() is Long.MAX_VALUE, so a renewal is never due.
    Flyover[] bought = buyer.buyPath(current, bandwidth, start, duration, lookFirst);
    Path boughtPath = current;
    if (current.getRawPath().length > 0) { // HummingbirdRequestPath refuses an empty path.
      boughtPath = new HummingbirdRequestPath(current, bought, this::onFirstPacket);
    }
    // Cleared before the path is published: a packet written with it right away sets it again.
    sentSinceBought = false;
    path = boughtPath;
    scionPath = current;
    flyovers = bought;
    expiry = expiryOf(bought);
  }

  /** When the first of the flyovers expires. Each AS may have rounded the duration up. */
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
    List<PathMetadata.PathInterface> x = a.getMetadata().getInterfaces();
    List<PathMetadata.PathInterface> y = b.getMetadata().getInterfaces();
    if (x.size() != y.size()) {
      return false;
    }
    for (int i = 0; i < x.size(); i++) {
      if (x.get(i).getIsdAs() != y.get(i).getIsdAs() || x.get(i).getId() != y.get(i).getId()) {
        return false;
      }
    }
    return true;
  }

  /** Also forgets the path, so that {@link #getPath()} returns null afterwards. */
  @Override
  public synchronized void close() {
    super.close();
    path = null;
    scionPath = null;
    flyovers = null;
    roundStart = 0;
    attempts = 0;
    nextAttemptAt = 0;
    expiry = 0; // as in a new selector: a reopened one buys at once, not when the old ones expire
    sentSinceBought = false;
    opened = false;
  }

  /**
   * @return the Hummingbird path with the bought flyovers, without them once they have expired, or
   *     the empty SCION path for a destination in the own AS; null before {@link #open}, after
   *     {@link #close} or if there is no path to the destination. Asking does not count as sending,
   *     only a packet written with the path does.
   */
  @Override
  public Path getPath() {
    return path;
  }

  /**
   * Makes a HummingbirdPathSelector for every destination of {@code send(buffer, address)} on a
   * channel that is not connected, with {@code
   * ScionDatagramChannel.newBuilder().pathSelectorsForSend(Factory.create(...))}. The channel keeps
   * one selector per IP address and port. Each buys when the application first sends to its
   * address, so that send waits for the purchase, and two addresses in the same AS cost two
   * purchases. A failed purchase makes that send throw an UncheckedIOException. A selector the
   * application no longer sends to renews at most once more.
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
     * @throws IllegalArgumentException unless 0 &lt; renewBefore &lt; duration - 10, already here
     *     rather than on the first send
     */
    public static PathSelectorFactory create(
        PathPolicy policy, FlyoverBuyer buyer, int bandwidth, int duration, int renewBefore) {
      checkRenewBefore(duration, renewBefore);
      return new Factory(policy, buyer, bandwidth, duration, renewBefore);
    }

    @Override
    public PathSelector createPathSelector(ScionService service) {
      return HummingbirdPathSelector.create(
          service, getDefaultPolicy(), buyer, bandwidth, duration, renewBefore);
    }
  }
}
