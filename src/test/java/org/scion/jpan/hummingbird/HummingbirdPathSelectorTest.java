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

import static org.junit.jupiter.api.Assertions.*;
import static org.scion.jpan.hummingbird.HummingbirdPathSelector.sameRoute;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.scion.jpan.PackageVisibilityHelper;
import org.scion.jpan.Path;
import org.scion.jpan.PathMetadata;
import org.scion.jpan.PathPolicy;
import org.scion.jpan.Scion;
import org.scion.jpan.ScionRuntimeException;
import org.scion.jpan.ScionSocketAddress;
import org.scion.jpan.ScionUtil;
import org.scion.jpan.internal.header.HummingbirdPathRaw;
import org.scion.jpan.selectors.PathSelectorFactory;
import org.scion.jpan.testutil.MockNetwork2;
import org.scion.jpan.testutil.TestUtil;

/**
 * HummingbirdPathSelector on JPAN's mock tiny4, from AS 112 over AS 110 to AS 111. The test owns
 * the clock, the alarms and the buyer, so nothing waits and every second is exact. The buyer logs
 * each call: "buy at 5 for 4" is a new purchase in second 5 for a window that starts in second 4,
 * and "retry" is a purchase that looks first for what was paid. No router checks the flyovers here;
 * LiveTiny4Test in hbird-conformance does.
 */
class HummingbirdPathSelectorTest {

  private static final ScionSocketAddress REMOTE =
      ScionSocketAddress.from(
          ScionUtil.parseIA("1-ff00:0:111"), InetAddress.getLoopbackAddress(), 12345);
  private static final ScionSocketAddress LOCAL =
      ScionSocketAddress.from(
          ScionUtil.parseIA("1-ff00:0:112"), InetAddress.getLoopbackAddress(), 12345);

  private static final int ASES = 3; // on both routes

  /** What the path lookup finds. The mock tiny4 has two links from 112 to 110, so two routes. */
  private enum Network {
    ROUTE_A,
    ROUTE_A_NEW_BYTES,
    ROUTE_B,
    NO_PATH,
    LOOKUP_FAILS
  }

  private volatile Network network = Network.ROUTE_A;

  private final PathPolicy policy =
      paths -> {
        if (network == Network.LOOKUP_FAILS) {
          throw new ScionRuntimeException("down");
        }
        if (network == Network.NO_PATH) {
          return Collections.<Path>emptyList();
        }
        List<Path> sorted = new ArrayList<>(PathPolicy.MIN_HOPS.filter(paths));
        if (network == Network.ROUTE_B) {
          Collections.reverse(sorted);
        }
        if (network == Network.ROUTE_A_NEW_BYTES) {
          sorted.set(0, withNewBytes(sorted.get(0)));
        }
        return sorted;
      };

  // The selector's clock in Unix seconds. It starts an hour back, because writePath() checks with
  // the real clock that a flyover has started, also one bought after advance().
  private final long start = System.currentTimeMillis() / 1000 - 3600;
  private long clock = start;
  private final Map<FutureTask<?>, Long> alarms = new LinkedHashMap<>(); // alarm, second it is due

  private final FakeBuyer buyer = new FakeBuyer();
  private MockNetwork2 nw = null;
  private HummingbirdPathSelector selector = null;

  @BeforeEach
  void beforeEach() {
    // start(), not startPS(): only the mock control service knows both routes.
    nw = MockNetwork2.start(MockNetwork2.Topology.TINY4, "ASff00_0_112");
  }

  @AfterEach
  void afterEach() {
    if (selector != null) {
      selector.close();
    }
    nw.close();
  }

  /**
   * open() buys for the SCION path of the superclass, a second open() changes nothing, and close()
   * forgets the path.
   */
  @Test
  void testOpenBuys() {
    open(60, 20);
    assertEquals(5, selector.getPath().getPathType());
    assertEquals(ASES, flyovers(), "one flyover per AS");
    assertThrows(IllegalStateException.class, () -> selector.open(REMOTE));
    assertEquals(ASES, flyovers(), "the second open() closed the selector");
    assertAsked("buy at 0 for -1");
    selector.close();
    assertNull(selector.getPath());
  }

  /** A failed purchase or path lookup makes open() throw and closes the selector again. */
  @Test
  void testOpenFails() {
    selector = new TestSelector(60, 20);
    buyer.down = true;
    assertThrows(UncheckedIOException.class, () -> selector.open(REMOTE));
    assertFalse(selector.isOpen());

    buyer.down = false;
    network = Network.LOOKUP_FAILS;
    assertThrows(ScionRuntimeException.class, () -> selector.open(REMOTE));
    assertFalse(selector.isOpen(), "half open after a failed lookup");

    network = Network.ROUTE_A;
    selector.open(REMOTE);
    assertEquals(ASES, flyovers());
  }

  /** A destination in the own AS gets the empty SCION path and is never renewed. */
  @Test
  void testOpenLocalAs() {
    selector = new TestSelector(60, 20);
    selector.open(LOCAL);
    assertEquals(0, selector.getPath().getPathType()); // EMPTY
    advance(100);
    assertEquals(0, selector.getPath().getPathType());
    assertAsked("buy at 0 for -1");
  }

  /**
   * Without a path open() buys nothing. The selector buys when a path appears, although the
   * application cannot have sent yet, and the timer retries a failed purchase.
   */
  @Test
  void testOpenWithoutPath() {
    network = Network.NO_PATH;
    open(600, 20);
    assertNull(selector.getPath());
    assertAsked();
    buyer.down = true;
    change(Network.ROUTE_A);
    buyer.down = false;
    advance(1);
    assertAsked("buy at 0 for -1", "retry at 1 for -1");
    assertEquals(ASES, flyovers());
  }

  /** close() forgets the reservations and the retry: a reopened selector buys like a new one. */
  @Test
  void testCloseForgets() {
    open(600, 20); // reservations to second 599
    selector.close();
    advance(10);
    network = Network.NO_PATH;
    selector.open(REMOTE);
    buyer.down = true;
    change(Network.ROUTE_A); // The purchase fails, so a retry is due in second 11.
    selector.close();
    network = Network.NO_PATH;
    selector.open(REMOTE);
    buyer.down = false;
    change(Network.ROUTE_A);
    assertAsked("buy at 0 for -1", "buy at 10 for 9", "buy at 10 for 9");
    assertEquals(ASES, flyovers());
  }

  /**
   * The selector renews renewBefore seconds before the expiry, but only while the application
   * sends, which it learns from the first packet written with each path.
   */
  @Test
  void testRenewsOnlyWhileSending() {
    open(10, 4); // reservations to second 9
    send();
    advance(4);
    assertAsked("buy at 0 for -1");
    advance(1);
    assertAsked("buy at 5 for 4"); // reservations to second 14, renewal due in second 10
    assertEquals(ASES, flyovers());

    advance(5); // nothing sent with the renewed path
    assertAsked();
    send();
    assertAsked("buy at 10 for 9");
  }

  /** Expired flyovers leave the path. An idle selector buys new ones only for the next packet. */
  @Test
  void testExpiredFlyoversAreRemoved() {
    open(10, 4); // reservations to second 9
    advance(8);
    assertEquals(ASES, flyovers(), "removed before they expired");
    advance(1);
    assertEquals(5, selector.getPath().getPathType());
    assertEquals(0, flyovers(), "expired flyovers are still in the path");
    assertAsked("buy at 0 for -1");
    send();
    assertAsked("buy at 9 for 8");
    assertEquals(ASES, flyovers());
  }

  /**
   * A purchase can take seconds. Flyovers that expire meanwhile leave the path when it returns, and
   * the pause before a retry counts from the failure. open() offers no flyovers that expired during
   * its purchase.
   */
  @Test
  void testSlowPurchase() {
    open(10, 4); // reservations to second 9
    send();
    buyer.down = true;
    buyer.takes = 5;
    advance(5); // The renewal starts in second 5 and fails in second 10.
    assertEquals(0, flyovers(), "expired flyovers are still in the path");
    advance(8);
    assertAsked("buy at 0 for -1", "buy at 5 for 4", "retry at 11 for 4", "retry at 18 for 4");

    selector.close();
    buyer.down = false;
    buyer.takes = 12; // longer than the reservations last
    selector.open(REMOTE);
    assertEquals(0, flyovers(), "flyovers that expired during the purchase are in the path");
  }

  /**
   * A failed renewal keeps the path. The retry asks for the same window and looks first for what
   * the failed attempt paid. The renewal after it is a new purchase again.
   */
  @Test
  void testFailedRenewalIsRetried() {
    open(10, 4);
    Path first = send();
    buyer.down = true;
    advance(5);
    assertSame(first, selector.getPath(), "the old path stays after a failed renewal");
    buyer.down = false;
    advance(1);
    assertAsked("buy at 0 for -1", "buy at 5 for 4", "retry at 6 for 4");
    assertNotSame(first, selector.getPath());
    send(); // reservations to second 14
    advance(4);
    assertAsked("buy at 10 for 9");
  }

  /**
   * A renewal that keeps failing is retried after 1, 2, 4 and 8 s for the same window. Then it
   * pauses for one reservation duration and starts again with a new window. Meanwhile the flyovers
   * leave the path when they expire.
   */
  @Test
  void testRetryPauses() {
    open(10, 4); // reservations to second 9
    send();
    buyer.down = true;
    advance(8);
    assertEquals(ASES, flyovers(), "removed before they expired");
    advance(1);
    assertEquals(0, flyovers(), "expired flyovers are still in the path");
    advance(20);
    assertAsked(
        "buy at 0 for -1",
        "buy at 5 for 4",
        "retry at 6 for 4",
        "retry at 8 for 4",
        "retry at 12 for 4",
        "retry at 20 for 4");
    advance(1);
    assertAsked("buy at 30 for 29");
  }

  /**
   * A purchase that finds nothing to buy is no error: the selector sends without flyovers and asks
   * again when a renewal would be due.
   */
  @Test
  void testNothingToBuyAsksAgain() {
    buyer.empty = true;
    open(10, 4);
    assertEquals(5, selector.getPath().getPathType());
    assertEquals(0, flyovers(), "flyovers without an asset");
    buyer.empty = false;
    send();
    advance(4);
    assertAsked("buy at 0 for -1");
    advance(1);
    assertAsked("buy at 5 for 4");
    assertEquals(ASES, flyovers());
  }

  /**
   * On a new route a sending selector buys at once, not only when a renewal is due. It switches
   * after the purchase, so that a route that still works keeps its flyovers until then.
   */
  @Test
  void testRouteChangeBuys() {
    open(600, 20);
    Path first = send();
    advance(3);
    change(Network.ROUTE_B);
    assertAsked("buy at 0 for -1", "buy at 3 for 2");
    assertSame(first, buyer.offered, "switched before the purchase");
    assertFalse(sameRoute(first, selector.getPath()), "still on the old route");
    assertTrue(sameRoute(buyer.path, selector.getPath()), "bought for the old route");
    assertEquals(ASES, flyovers());
  }

  /** If the purchase for a new route fails, the selector follows without flyovers and retries. */
  @Test
  void testRouteChangeFollowsWhenPurchaseFails() {
    open(600, 20);
    Path first = send();
    advance(3);
    buyer.down = true;
    change(Network.ROUTE_B);
    assertFalse(sameRoute(first, selector.getPath()), "still on the old route");
    assertEquals(5, selector.getPath().getPathType());
    assertEquals(0, flyovers(), "flyovers of the old route");
    buyer.down = false;
    advance(1);
    assertAsked("buy at 0 for -1", "buy at 3 for 2", "retry at 4 for 2");
    assertEquals(ASES, flyovers());
  }

  /** An idle selector follows to a new route without flyovers and buys for the next packet. */
  @Test
  void testRouteChangeFollowsWhileIdle() {
    open(600, 20);
    Path first = selector.getPath();
    advance(3);
    change(Network.ROUTE_B);
    assertFalse(sameRoute(first, selector.getPath()), "still on the old route");
    assertEquals(0, flyovers(), "flyovers of the old route");
    assertAsked("buy at 0 for -1");
    send();
    assertAsked("buy at 3 for 2");
    assertEquals(ASES, flyovers());
  }

  /** New bytes for the same route keep the flyovers and need no purchase. */
  @Test
  void testNewBytesKeepFlyovers() {
    open(600, 20);
    byte[] before = selector.getPath().getRawPath();
    change(Network.ROUTE_A_NEW_BYTES);
    assertFalse(Arrays.equals(before, selector.getPath().getRawPath()), "still the old bytes");
    assertEquals(ASES, flyovers(), "the flyovers of the route are lost");
    assertAsked("buy at 0 for -1");
  }

  /**
   * Without a SCION path the selector offers none and buys nothing. When the route returns, it
   * offers the reservations it still has, and buys if a renewal fell due meanwhile.
   */
  @Test
  void testNoPath() {
    open(10, 4); // reservations to second 9, renewal due in second 5
    send();
    change(Network.NO_PATH);
    assertNull(selector.getPath(), "a path although the superclass has none");
    change(Network.ROUTE_A);
    assertEquals(ASES, flyovers(), "the reservations for the route are lost");

    change(Network.NO_PATH);
    advance(5);
    assertAsked("buy at 0 for -1");
    change(Network.ROUTE_A);
    assertAsked("buy at 5 for 4");
    assertEquals(ASES, flyovers());
  }

  /** Reservations that expired while there was no path are not offered when the route returns. */
  @Test
  void testNoPathUntilExpiry() {
    open(10, 4); // reservations to second 9
    change(Network.NO_PATH);
    advance(9);
    change(Network.ROUTE_A);
    assertEquals(0, flyovers(), "expired flyovers are in the path");
    assertAsked("buy at 0 for -1");
    send();
    assertAsked("buy at 9 for 8");
  }

  /** A duration must fit the 16 bits of ResDuration, and renewBefore must leave time to renew. */
  @Test
  void testArguments() {
    assertRejected(65536, 600);
    assertRejected(60, 0);
    assertRejected(60, 59);
    new TestSelector(65535, 600).close();
    new TestSelector(60, 58).close();
  }

  /**
   * The factory's selectors buy with the factory's values. This test alone runs on the real clock
   * and timer: 3 s reservations renewed 1 s ahead are due 1 to 2 s after open().
   */
  @Test
  void testFactory() {
    PathSelectorFactory factory = HummingbirdPathSelector.Factory.create(policy, buyer, 1000, 3, 1);
    selector =
        assertInstanceOf(
            HummingbirdPathSelector.class, factory.createPathSelector(Scion.defaultService()));
    selector.open(REMOTE);
    send();
    for (int i = 0; i < 40 && buyer.calls.size() < 2; i++) {
      TestUtil.sleep(100);
    }
    assertEquals(2, buyer.calls.size(), "no renewal within 4 s");
    assertEquals(1000, buyer.bandwidth);
    assertEquals(3, buyer.duration);
  }

  /** The path is renewed for the flyover that ends first: each AS may round the duration up. */
  @Test
  void testExpiryOf() {
    Flyover late = new Flyover(0, 1, 1, 1, 1000, 30, new byte[16]);
    Flyover early = new Flyover(2, 1, 2, 1, 1000, 20, new byte[16]);
    assertEquals(1020, HummingbirdPathSelector.expiryOf(new Flyover[] {late, early, null}));
  }

  /** Only ASes and interfaces count: new bytes for the same route keep the flyovers. */
  @Test
  void testSameRoute() {
    long a = ScionUtil.parseIA("1-ff00:0:112");
    long b = ScionUtil.parseIA("1-ff00:0:110");
    long c = ScionUtil.parseIA("1-ff00:0:111");
    byte[] raw = HummingbirdRequestPathTest.TINY4_PATH;
    byte[] otherMac = raw.clone();
    otherMac[otherMac.length - 1] ^= 0x55;
    Path path = FlyoverBuyerTest.path(raw, a, 1, b, 2, b, 1, c, 41);
    assertTrue(sameRoute(path, FlyoverBuyerTest.path(otherMac, a, 1, b, 2, b, 1, c, 41)));
    assertFalse(sameRoute(path, FlyoverBuyerTest.path(raw, a, 1, b, 2, b, 3, c, 41))); // interface
    assertFalse(sameRoute(path, FlyoverBuyerTest.path(raw, a, 1, b, 2, b, 1, a, 41))); // AS
    assertFalse(sameRoute(path, FlyoverBuyerTest.path(raw, a, 1, b, 2))); // shorter
  }

  /** Copies a path with other bytes, as the superclass gets it when the segments are renewed. */
  private static Path withNewBytes(Path path) {
    byte[] raw = path.getRawPath().clone();
    raw[raw.length - 1] ^= 0x55;
    PathMetadata metadata = PathMetadata.newBuilder().from(path.getMetadata()).setRaw(raw).build();
    InetSocketAddress dst = new InetSocketAddress(path.getRemoteAddress(), path.getRemotePort());
    return PackageVisibilityHelper.createRequestPath(metadata, dst);
  }

  /** Opens a selector to AS 111 in second 0. */
  private void open(int duration, int renewBefore) {
    selector = new TestSelector(duration, renewBefore);
    selector.open(REMOTE);
  }

  /** Writes one packet as the channel does, then runs the alarms that are due. */
  private Path send() {
    Path path = selector.getPath();
    path.writePath(ByteBuffer.allocate(1000), 200);
    advance(0);
    return path;
  }

  /** Changes what the lookup finds, lets the selector look again and runs the alarms. */
  private void change(Network to) {
    network = to;
    selector.refresh();
    advance(0);
  }

  /** Moves the clock second by second and runs the alarms that fall due. */
  private void advance(int seconds) {
    for (long end = clock + seconds; ; clock++) {
      for (FutureTask<?> alarm = due(); alarm != null; alarm = due()) {
        alarms.remove(alarm);
        alarm.run();
      }
      if (clock >= end) {
        return;
      }
    }
  }

  private FutureTask<?> due() {
    for (Map.Entry<FutureTask<?>, Long> alarm : alarms.entrySet()) {
      if (alarm.getValue() <= clock) {
        return alarm.getKey();
      }
    }
    return null;
  }

  /** Checks what the buyer was asked since the last check. */
  private void assertAsked(String... expected) {
    assertEquals(Arrays.asList(expected), buyer.calls);
    buyer.calls.clear();
  }

  /** Checks that the selector and the factory both reject the times. */
  private void assertRejected(int duration, int renewBefore) {
    assertThrows(IllegalArgumentException.class, () -> new TestSelector(duration, renewBefore));
    assertThrows(
        IllegalArgumentException.class,
        () -> HummingbirdPathSelector.Factory.create(policy, buyer, 1000, duration, renewBefore));
  }

  /** Counts the flyovers in the selector's path: each takes 5 lines instead of 3. */
  private int flyovers() {
    byte[] bytes = selector.getPath().getRawPath();
    HummingbirdPathRaw raw = HummingbirdPathRaw.create(ByteBuffer.wrap(bytes));
    int lines = raw.getSegLen(0) + raw.getSegLen(1) + raw.getSegLen(2);
    return (lines - 3 * raw.getHopFieldCount()) / 2;
  }

  /** A selector that reads the test's clock and leaves its alarms to {@link #advance}. */
  private class TestSelector extends HummingbirdPathSelector {

    TestSelector(int duration, int renewBefore) {
      super(Scion.defaultService(), policy, buyer, 1000, duration, renewBefore);
    }

    @Override
    long now() {
      return clock;
    }

    @Override
    protected Future<?> addOneTimeTask(Runnable task, long delayMs) {
      FutureTask<?> alarm = new FutureTask<>(task, null);
      alarms.put(alarm, clock + delayMs / 1000);
      return alarm;
    }

    @Override
    public synchronized void close() {
      super.close();
      alarms.clear(); // The real timer cancels them too.
    }
  }

  /** Stands in for the marketplace: sells one flyover per AS, or nothing, or fails. */
  private class FakeBuyer extends FlyoverBuyer {

    final List<String> calls = new CopyOnWriteArrayList<>();
    boolean down; // the marketplace fails
    boolean empty; // no AS has an asset
    int takes; // seconds a call takes
    Path path; // of the last call
    Path offered; // what the selector offered during the last call
    int bandwidth;
    int duration;

    FakeBuyer() {
      super(null, 0);
    }

    @Override
    Flyover[] buyPath(Path path, int bandwidth, long from, int duration, boolean lookFirst)
        throws IOException {
      String kind = lookFirst ? "retry" : "buy";
      calls.add(kind + " at " + (clock - start) + " for " + (from - start));
      clock += takes;
      this.path = path;
      this.offered = selector.getPath();
      this.bandwidth = bandwidth;
      this.duration = duration;
      if (down) {
        throw new IOException("down");
      }
      if (path.getRawPath().length == 0) {
        return new Flyover[0]; // the own AS
      }
      byte[] bytes = HummingbirdRequestPath.toHummingbird(path);
      HummingbirdPathRaw raw = HummingbirdPathRaw.create(ByteBuffer.wrap(bytes));
      Flyover[] flyovers = new Flyover[raw.getHopFieldCount()];
      for (int i = 0; i < flyovers.length && !empty; i++) {
        if (raw.getCrossOver(i) != 1) { // AS 110 has two hop fields, only the first gets a flyover.
          int in = raw.getFlyoverIngress(i);
          int eg = raw.getFlyoverEgress(i);
          flyovers[i] = new Flyover(in, eg, i, 1, from, duration, new byte[16]);
        }
      }
      return flyovers;
    }
  }
}
