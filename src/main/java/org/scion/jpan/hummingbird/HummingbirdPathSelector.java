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

  /** Failed attempts of one purchase before the timer pauses it, see {@link #attempt}. */
  private static final int MAX_ATTEMPTS = 5;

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
  private long roundStart; // window start of the purchase being tried; 0: none
  private int attempts;
  private long nextAttemptAt; // Unix seconds

  // Own lock, so that write() never waits for a purchase.
  private final Object alarmLock = new Object();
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
   * Finds the SCION paths to remote and buys flyovers for the best one. A destination in the own AS
   * needs none, since no border router is on the way.
   *
   * @throws java.io.UncheckedIOException if the purchase fails; the selector is closed again, as
   *     for any other exception, also of the path lookup
   */
  @Override
  public synchronized void open(ScionSocketAddress remote) {
    if (isOpen()) {
      // Checked here already: the catch below would close a selector that is in use.
      throw new IllegalStateException("Path selector is already running");
    }
    try {
      super.open(remote);
      buy(super.getPath(), System.currentTimeMillis() / 1000 - BACKDATE, false);
    } catch (IOException e) {
      close();
      throw new UncheckedIOException(e);
    } catch (RuntimeException e) {
      close();
      throw e;
    }
    opened = true;
    // Nothing to do until the reservations are about to expire.
    setAlarm(expiry - renewBefore - System.currentTimeMillis() / 1000);
  }

  /** Runs {@link #renew} once after the given number of seconds. Replaces any alarm set before. */
  private void setAlarm(long seconds) {
    synchronized (alarmLock) {
      if (alarm != null) {
        alarm.cancel(false); // false: does not interrupt a renew() that is buying
      }
      alarm = addOneTimeTask(this::renew, TimeUnit.SECONDS.toMillis(seconds));
    }
  }

  /** Runs {@link #renew} now, because the superclass may have changed its path. */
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
   * Buys reservations when they are about to expire or the superclass changed the route, if a
   * purchase is {@link #wanted}. Then lets the selector's path {@link #follow} the superclass and
   * sets the next alarm.
   */
  private synchronized void renew() {
    if (!isOpen()) {
      return; // closed while this run waited for the lock
    }
    long now = System.currentTimeMillis() / 1000;
    Path current = null;
    try {
      current = super.getPath(); // refreshed by the superclass timer
      if (current != null && scionPath != null && !sameRoute(current, scionPath)) {
        expiry = 0; // nothing is bought for another route: as in a new selector, buy at once
      }
      if (now >= expiry - renewBefore && wanted(current) && now >= nextAttemptAt) {
        attempt(current, now);
      }
      // After the purchase, not before: until then a route that still works keeps its flyovers.
      follow(current, now);
    } catch (Exception e) {
      // Any exception that leaves this method skips the alarm below, and renew() never runs again.
      LOG.warn("Renewing the Hummingbird reservations failed: {}", e.toString());
    }
    setNextAlarm(now, current);
  }

  /**
   * Makes the selector's path follow the superclass: on its SCION path, with the flyovers as long
   * as they were bought for that route and have not expired.
   */
  private void follow(Path current, long now) {
    if (scionPath == null) {
      return; // no path yet: the first purchase publishes one
    }
    Path scion = current;
    if (scion == null) {
      scion = scionPath; // no SCION path at the moment: the last one stays
    }
    if (!sameRoute(scion, scionPath)) {
      // Nothing was bought for the new route (failed, paused or idle): send without flyovers.
      LOG.warn("No Hummingbird reservations for the new route yet, sending without them");
      publish(scion, new Flyover[0]);
    } else if (now >= expiry && flyovers.length > 0) {
      // Expired flyovers only get the packets demoted, and about 18 h after their start
      // ResStartOffset no longer fits its 16 bits (Appendix A.4): send without them.
      LOG.warn("Hummingbird reservations expired, sending without them until renewed");
      publish(scion, new Flyover[0]);
    } else if (!scion.equals(scionPath)) {
      // New bytes for the same route keep the flyovers: Ak covers the interfaces and the window,
      // not the SCION hop fields.
      publish(scion, flyovers);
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

  /**
   * Sets the alarm for the next run of {@link #renew}.
   *
   * @param current the SCION path of the superclass, null if there is none
   */
  private void setNextAlarm(long now, Path current) {
    if (now < expiry - renewBefore) {
      // Nothing to do until the reservations are about to expire.
      setAlarm(expiry - renewBefore - now);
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
   */
  private void attempt(Path current, long now) {
    if (roundStart == 0) {
      roundStart = now - BACKDATE;
    }
    try {
      // The first attempt of a window cannot find anything.
      buy(current, roundStart, attempts > 0);
      roundStart = 0;
      attempts = 0;
      nextAttemptAt = 0;
    } catch (Exception e) {
      attempts++;
      if (attempts >= MAX_ATTEMPTS) {
        nextAttemptAt = now + duration;
        roundStart = 0;
        attempts = 0;
      } else {
        nextAttemptAt = now + (1L << (attempts - 1));
      }
      LOG.warn(
          "Buying Hummingbird reservations failed, next try in {} s: {}",
          nextAttemptAt - now,
          e.toString());
    }
  }

  /**
   * Buys flyovers for a SCION path and switches to them. Does nothing while there is no path to the
   * destination; the channel then reports it on write(). If no AS sells a fitting reservation, the
   * selector sends without flyovers and asks again when reservations bought now would be about to
   * expire.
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
    long end = expiryOf(bought);
    if (bought.length > 0 && end == Long.MAX_VALUE) {
      // No AS had a fitting asset. Ask again when reservations bought now would be about to expire.
      bought = new Flyover[0]; // none, so that follow() does not report them as expired
      end = start + duration;
    }
    // Cleared before the path is published: a packet written with it right away sets it again.
    sentSinceBought = false;
    publish(current, bought);
    expiry = end;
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
