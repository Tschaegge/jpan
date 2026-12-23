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

import java.util.Arrays;
import java.util.Objects;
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
 * and renews them in the background while the application sends. Without flyovers, packets are sent
 * best effort. Use it with {@code ScionDatagramChannel.newBuilder().pathSelectorForConnect(...)},
 * or with {@link Factory} for {@code send(buffer, address)}.
 */
public class HummingbirdPathSelector extends PathSelectorWithRefresh {

  private static final Logger LOG = LoggerFactory.getLogger(HummingbirdPathSelector.class);

  /**
   * Reservations start this many seconds before the purchase. Routers check that a reservation has
   * started without allowing for clock skew (Appendix A.7), which Section 3.2 bounds at 0.5 s.
   */
  private static final int BACKDATE = 1;

  private final FlyoverBuyer buyer;
  private final int bandwidth;
  private final int duration;
  private final int renewBefore;

  // This lock protects the fields below. The superclass holds its own during a path lookup.
  private final Object lock = new Object();

  // These fields describe the last purchase. Times are in Unix seconds.
  private Path boughtFor;
  private Flyover[] flyovers;
  private Path path;
  private long expiry;

  // These fields control the next purchase.
  Thread purchase = new Thread(); // The test waits for it.
  private int pause = 1; // in seconds
  private long pauseEnd;
  private long windowStart; // It is 0 after a successful purchase.

  /**
   * @param service finds the SCION paths
   * @param policy ranks the SCION paths, as for {@link PathSelectorWithRefresh}
   * @param buyer buys the flyovers
   * @param bandwidth in kbit/s, for every AS
   * @param duration length of the reservations in seconds
   * @param renewBefore how many seconds before the reservations expire new ones are bought. If no
   *     packet is sent during this time, the next packets have no flyovers.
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
   * purchase fails, the selector sends without flyovers and tries again.
   */
  @Override
  public void open(ScionSocketAddress remote) {
    try {
      super.open(remote);
    } catch (ScionRuntimeException e) {
      close(); // Otherwise the superclass stays half open, and the next open() throws.
      throw e;
    }
    Path route = super.getPath();
    synchronized (lock) {
      pause = 1; // A reopened selector keeps its last purchase, but not the pause.
      pauseEnd = 0;
      if (isDue(route)) {
        buy(route);
      }
    }
  }

  /**
   * Returns the path for the next packet. Starts a purchase if flyovers are missing or expire soon,
   * so each call counts as sending.
   */
  @Override
  public Path getPath() {
    Path route = super.getPath();
    synchronized (lock) {
      if (isDue(route)) {
        pauseEnd = now() + 1; // This allows one purchase per second, even if the route flaps.
        purchase = new Thread(() -> buy(route), "Hummingbird-Purchase");
        purchase.setDaemon(true);
        purchase.start();
      }
      if (route == null || !isCovered(route, now())) {
        return route;
      }
      if (route != boughtFor) { // The new path can have other MACs or another host.
        path = new HummingbirdRequestPath(route, flyovers);
        boughtFor = route;
      }
      return path;
    }
  }

  /** Avoids the lock of the superclass, because getPath() must not wait for a path lookup. */
  @Override
  public boolean isOpen() {
    return getRemoteSocketAddress() != null;
  }

  /**
   * Buys flyovers for the route. A retry keeps the window until half of it is over, so that it
   * finds what a failed purchase paid for. This never runs twice at the same time.
   */
  private void buy(Path route) {
    boolean retry = now() - windowStart < duration / 2;
    if (!retry) {
      windowStart = now() - BACKDATE;
    }
    try {
      Flyover[] bought = buyer.buyPath(route, bandwidth, windowStart, duration, retry);
      synchronized (lock) {
        path = new HummingbirdRequestPath(route, bought);
        boughtFor = route;
        flyovers = bought;
        // Each AS may round the duration up differently, so the first end counts.
        expiry =
            Arrays.stream(bought)
                .filter(Objects::nonNull)
                .mapToLong(f -> f.getStartTime() + f.getDuration())
                .min()
                .orElse(now() + duration); // Nothing is for sale, so it asks again later.
        pause = 1;
        windowStart = 0;
      }
    } catch (Exception e) {
      synchronized (lock) {
        LOG.warn(
            "Buying Hummingbird reservations failed, next try in {} s: {}", pause, e.toString());
        pauseEnd = now() + pause;
        pause = Math.min(2 * pause, duration);
      }
    }
  }

  /** Checks whether to buy flyovers for the route now. The empty path of the own AS needs none. */
  private boolean isDue(Path route) {
    return route != null
        && route.getRawPath().length > 0
        && !isCovered(route, now() + renewBefore)
        && now() >= pauseEnd
        && !purchase.isAlive();
  }

  /** Checks whether the last purchase is for this route and still valid at the given time. */
  private boolean isCovered(Path route, long time) {
    return time < expiry && (route == boughtFor || sameRoute(route, boughtFor));
  }

  /** Checks whether both paths cross the same ASes through the same interfaces. */
  private static boolean sameRoute(Path a, Path b) {
    return ScionUtil.toStringPath(a.getMetadata()).equals(ScionUtil.toStringPath(b.getMetadata()));
  }

  /** Returns the time in Unix seconds. The test replaces it. */
  long now() {
    return System.currentTimeMillis() / 1000;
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
