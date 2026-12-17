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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.scion.jpan.Path;
import org.scion.jpan.PathPolicy;
import org.scion.jpan.Scion;
import org.scion.jpan.ScionRuntimeException;
import org.scion.jpan.ScionService;
import org.scion.jpan.ScionSocketAddress;
import org.scion.jpan.ScionUtil;
import org.scion.jpan.internal.header.HummingbirdPathRaw;
import org.scion.jpan.proto.hummingbird.Marketplace;
import org.scion.jpan.selectors.PathSelectorFactory;
import org.scion.jpan.testutil.MockNetwork2;
import org.scion.jpan.testutil.TestUtil;

/**
 * HummingbirdPathSelector on JPAN's mock tiny4, from AS 112 to AS 111, with a mock marketplace. No
 * router checks the flyovers here; LiveTiny4Test in hbird-conformance does.
 */
class HummingbirdPathSelectorTest {

  private static final ScionSocketAddress REMOTE =
      ScionSocketAddress.from(
          ScionUtil.parseIA("1-ff00:0:111"), InetAddress.getLoopbackAddress(), 12345);

  private static final String SERVICE = "/proto.hummingbird.v1.MarketplaceService/";

  private final MockWebServer marketplace = new MockWebServer();

  private final AtomicBoolean noPaths = new AtomicBoolean(false);
  private final AtomicBoolean swapped = new AtomicBoolean(false);

  /** MIN_HOPS, unless a test sets noPaths (no path at all) or swapped (the other route first). */
  private final PathPolicy policy =
      paths -> {
        if (noPaths.get()) {
          return Collections.<Path>emptyList();
        }
        List<Path> sorted = new ArrayList<>(PathPolicy.MIN_HOPS.filter(paths));
        if (swapped.get()) {
          Collections.reverse(sorted);
        }
        return sorted;
      };

  private MockNetwork2 nw = null;
  private HummingbirdPathSelector selector = null;

  @BeforeEach
  void beforeEach() throws IOException {
    nw = MockNetwork2.startPS(MockNetwork2.Topology.TINY4, "ASff00_0_112");
    marketplace.start();
  }

  @AfterEach
  void afterEach() throws IOException {
    if (selector != null) {
      selector.close();
      selector = null;
    }
    nw.close();
    marketplace.shutdown();
  }

  /** open() buys for the selector's SCION path, close() forgets the Hummingbird path. */
  @Test
  void testOpenBuys() {
    selector = newSelector(60, 20);
    int requests = enqueuePurchase();
    selector.open(REMOTE);
    assertEquals(5, selector.getPath().getPathType());
    assertEquals(requests, marketplace.getRequestCount());
    int ases = (requests - 1) / 2;
    assertEquals(ases, flyoverCount(selector.getPath()), "one flyover per AS");
    selector.close();
    assertNull(selector.getPath());
  }

  /** A failed purchase makes open() throw, and the selector is closed again. */
  @Test
  void testOpenFails() {
    selector = newSelector(60, 20);
    marketplace.enqueue(new MockResponse().setResponseCode(503).setBody("{\"code\":\"down\"}"));
    assertThrows(UncheckedIOException.class, () -> selector.open(REMOTE));
    assertFalse(selector.isOpen());
  }

  /** A failed path lookup makes open() throw too, and the selector can be opened again. */
  @Test
  void testOpenFailsAtLookup() {
    AtomicBoolean down = new AtomicBoolean(true);
    PathPolicy failing =
        paths -> {
          if (down.get()) {
            throw new ScionRuntimeException("down");
          }
          return policy.filter(paths);
        };
    selector =
        HummingbirdPathSelector.create(Scion.defaultService(), failing, buyer(), 1000, 60, 20);
    assertThrows(ScionRuntimeException.class, () -> selector.open(REMOTE));
    assertFalse(selector.isOpen(), "half open after a failed lookup");
    down.set(false);
    enqueuePurchase();
    selector.open(REMOTE);
    assertEquals(5, selector.getPath().getPathType());
  }

  /**
   * A destination in the own AS has no border router on the way: open() buys nothing, and the
   * channel gets the empty SCION path, also later when the timer has looked at it.
   */
  @Test
  void testOpenLocalAs() {
    selector = newSelector(60, 20);
    ScionSocketAddress local =
        ScionSocketAddress.from(
            ScionUtil.parseIA("1-ff00:0:112"), InetAddress.getLoopbackAddress(), 12345);
    selector.open(local);
    assertEquals(0, selector.getPath().getPathType()); // EMPTY
    selector.refresh(); // wakes renew()
    TestUtil.sleep(500);
    assertEquals(0, selector.getPath().getPathType());
    assertEquals(0, marketplace.getRequestCount());
  }

  /**
   * close() forgets the reservations it threw away. Reopened at a moment without a path, the
   * selector buys as soon as a path appears, as open() would have, not only when the discarded
   * reservations would have been about to expire, 570 s later here.
   */
  @Test
  void testReopenWithoutPathBuysWhenPathAppears() {
    selector = newSelector(600, 20);
    enqueuePurchase();
    selector.open(REMOTE); // buys reservations that run for about 590 s more
    selector.close();

    noPaths.set(true);
    selector.open(REMOTE); // no path, so nothing to buy
    assertNull(selector.getPath());
    enqueuePurchase();
    noPaths.set(false);
    selector.refresh();
    await(4, () -> selector.getPath() != null);
    assertNotNull(selector.getPath(), "no purchase within 4 s after the path appeared");
    assertEquals(5, selector.getPath().getPathType());
  }

  /**
   * A first purchase that fails is tried again by the timer, although there is no Hummingbird path
   * yet whose packets could wake it. The selector opens without a path, then a path appears and the
   * marketplace fails once.
   */
  @Test
  void testFirstPurchaseIsRetried() {
    noPaths.set(true);
    selector = newSelector(600, 20);
    selector.open(REMOTE); // no path, so nothing to buy
    assertNull(selector.getPath());
    marketplace.enqueue(new MockResponse().setResponseCode(503).setBody("{\"code\":\"down\"}"));
    enqueuePurchase(true);
    noPaths.set(false);
    selector.refresh(); // a path appears, and the purchase for it fails
    await(4, () -> selector.getPath() != null);
    assertNotNull(selector.getPath(), "no second attempt within 4 s");
    assertEquals(5, selector.getPath().getPathType());
  }

  /**
   * 10 s reservations start 1 s back and are renewed 5 s ahead, so the renewal is due 4 s after the
   * start of the second in which they were bought. Bought at 12.85 s, the start is 11 s and the
   * renewal is due at 16 s. The alarm is set in whole seconds, so it rings up to a second after
   * that: 3 to 5 s after the purchase. Not after 1 s (an expiry never updated) and not only at
   * expiry (8 s and later).
   */
  @Test
  void testRenews() {
    selector = newSelector(10, 5);
    int requests = enqueuePurchase();
    enqueuePurchase();
    enqueuePurchase(); // spare, so that a late renewal does not wait for an answer
    selector.open(REMOTE);
    Path first = send();
    TestUtil.sleep(2000);
    assertEquals(requests, marketplace.getRequestCount(), "no purchase before it is due");
    await(4, () -> selector.getPath() != first);
    assertNotSame(first, selector.getPath(), "renewed before the reservations expired");
    assertEquals(2 * requests, marketplace.getRequestCount());
  }

  /**
   * A failed renewal keeps the old path, which is still valid, and the timer tries again a second
   * later; first it looks for what the failed attempt may have paid. 10 s reservations renewed 7 s
   * ahead are due 2 to 3 s after open().
   */
  @Test
  void testRenewalFailureKeepsPath() {
    selector = newSelector(10, 7);
    int requests = enqueuePurchase();
    marketplace.enqueue(new MockResponse().setResponseCode(503).setBody("{\"code\":\"down\"}"));
    enqueuePurchase(true);
    enqueuePurchase(); // spare
    selector.open(REMOTE);
    Path first = send();
    await(4, () -> marketplace.getRequestCount() > requests);
    TestUtil.sleep(300); // the failed attempt has been handled, the next one is ~0.7 s away
    assertSame(first, selector.getPath(), "the old path stays after a failed renewal");
    await(3, () -> selector.getPath() != first);
    assertNotSame(first, selector.getPath(), "the timer tried again");
  }

  /**
   * A renewal that keeps failing is tried five times, all for the same window, with pauses of 1, 2,
   * 4 and 8 s in between, and then given up for one reservation duration. 10 s reservations renewed
   * 7 s ahead are due 2 to 3 s after open(). Every attempt fails at its first call: the first at
   * its search, the others at FetchReservations, since a retry first looks for what was paid.
   */
  @Test
  void testRetryPauses() throws Exception {
    selector = newSelector(10, 7);
    int requests = enqueuePurchase();
    for (int i = 0; i < 6; i++) { // five failures, and one for an attempt that must not come
      marketplace.enqueue(new MockResponse().setResponseCode(503).setBody("{\"code\":\"down\"}"));
    }
    selector.open(REMOTE);
    send(); // the application sends, so the selector renews
    for (int i = 0; i < requests; i++) {
      marketplace.takeRequest(); // the purchase of open()
    }
    long[] at = new long[5];
    long[] start = new long[5];
    for (int i = 0; i < 5; i++) {
      RecordedRequest call = marketplace.takeRequest(10, TimeUnit.SECONDS);
      assertNotNull(call, "attempt " + (i + 1));
      at[i] = System.nanoTime();
      byte[] body = call.getBody().readByteArray();
      if (i == 0) {
        assertEquals(SERVICE + "SearchAssets", call.getPath(), "the first attempt buys");
        start[i] = Marketplace.SearchAssetsRequest.parseFrom(body).getStartsAtLatest().getSeconds();
      } else {
        assertEquals(SERVICE + "FetchReservations", call.getPath(), "a retry looks first");
        start[i] = Marketplace.FetchReservationsRequest.parseFrom(body).getStartsAt().getSeconds();
      }
    }
    long[] pauses = {1, 2, 4, 8};
    for (int i = 0; i < 4; i++) {
      double seconds = (at[i + 1] - at[i]) / 1e9;
      assertEquals(pauses[i], seconds, 0.5, "pause after attempt " + (i + 1));
      assertEquals(start[0], start[i + 1], "attempt " + (i + 2) + " asks for another window");
    }
    assertNull(marketplace.takeRequest(3, TimeUnit.SECONDS), "an attempt after the fifth");
  }

  /**
   * The renewal after one that needed a second attempt is a new purchase: it buys without looking
   * first, for a new window. 10 s reservations renewed 7 s ahead are due 2 to 3 s after a purchase.
   */
  @Test
  void testRenewalAfterRetryIsNew() throws Exception {
    selector = newSelector(10, 7);
    int requests = enqueuePurchase();
    marketplace.enqueue(new MockResponse().setResponseCode(503).setBody("{\"code\":\"down\"}"));
    int retry = enqueuePurchase(true);
    enqueuePurchase();
    enqueuePurchase(); // spare, so that a wrong renewal does not wait for an answer
    selector.open(REMOTE);
    Path first = send(); // the application sends, so the selector renews
    for (int i = 0; i < requests; i++) {
      marketplace.takeRequest(); // the purchase of open()
    }
    RecordedRequest failed = marketplace.takeRequest(5, TimeUnit.SECONDS);
    assertNotNull(failed, "no renewal");
    long window = startsAtLatest(failed);
    for (int i = 0; i < retry; i++) {
      assertNotNull(marketplace.takeRequest(3, TimeUnit.SECONDS), "no second attempt");
    }
    await(2, () -> selector.getPath() != first);
    send(); // with the renewed path, so the selector renews again

    RecordedRequest next = marketplace.takeRequest(5, TimeUnit.SECONDS);
    assertNotNull(next, "no renewal after the retried one");
    assertEquals(SERVICE + "SearchAssets", next.getPath(), "the next renewal looks first");
    assertTrue(startsAtLatest(next) > window, "the next renewal asks for the old window");
  }

  /**
   * The selector renews only while the application sends, which it notices by the first packet
   * written with each Hummingbird path; the test watches the purchases through the marketplace. 10
   * s reservations renewed 7 s ahead are due 2 to 3 s after a purchase. Three phases: one packet,
   * so the first renewal happens; nothing sent for 3.5 s, so no renewal although one is due; one
   * packet again, which sets the alarm, so the next purchase follows at once.
   */
  @Test
  void testRenewsOnlyWhileSending() {
    selector = newSelector(10, 7);
    int requests = enqueuePurchase();
    enqueuePurchase();
    enqueuePurchase();
    enqueuePurchase(); // spare, so that a wrong renewal does not wait for an answer
    selector.open(REMOTE);
    send(); // one packet
    await(5, () -> marketplace.getRequestCount() >= 2 * requests);
    assertEquals(2 * requests, marketplace.getRequestCount(), "renewed while sending");

    TestUtil.sleep(3500); // nothing sent
    assertEquals(2 * requests, marketplace.getRequestCount(), "no purchase while idle");

    send(); // one packet after the pause
    await(5, () -> marketplace.getRequestCount() >= 3 * requests);
    assertEquals(3 * requests, marketplace.getRequestCount(), "bought again once sending");
  }

  /**
   * When the superclass switches to another route, onPathUpdate() wakes renew(), which buys for the
   * new route at once, not only when the old reservations are about to expire, minutes later with
   * 600 s reservations. The mock tiny4 has two links from 112 to 110, so two routes to 111; the
   * policy swaps them on demand.
   */
  @Test
  void testRouteChangeBuys() {
    // start(), not startPS(): only the mock control service knows both routes.
    nw.close();
    nw = MockNetwork2.start(MockNetwork2.Topology.TINY4, "ASff00_0_112");
    assertTrue(Scion.defaultService().getPaths(REMOTE).size() >= 2, "two routes to 111");
    selector = newSelector(600, 20);
    int requests = enqueuePurchase();
    selector.open(REMOTE);
    Path first = send(); // the application sends, so the new route is worth buying for
    enqueuePurchase();
    swapped.set(true);
    selector.refresh();
    await(4, () -> selector.getPath() != first);
    assertEquals(2 * requests, marketplace.getRequestCount(), "bought for the new route");
    assertFalse(HummingbirdPathSelector.sameRoute(first, selector.getPath()), "the new route");
  }

  /**
   * A failed purchase for a new route does not keep the selector on the old one: it sends on the
   * new route without flyovers, and the timer buys them a second later.
   */
  @Test
  void testRouteChangeFollowsWhenPurchaseFails() {
    // start(), not startPS(): only the mock control service knows both routes.
    nw.close();
    nw = MockNetwork2.start(MockNetwork2.Topology.TINY4, "ASff00_0_112");
    selector = newSelector(600, 20);
    enqueuePurchase();
    selector.open(REMOTE);
    Path first = send(); // the application sends, so the new route is worth buying for
    marketplace.enqueue(new MockResponse().setResponseCode(503).setBody("{\"code\":\"down\"}"));
    swapped.set(true);
    selector.refresh();
    await(4, () -> selector.getPath() != first);
    assertFalse(sameRoute(first, selector.getPath()), "still on the old route");
    assertEquals(5, selector.getPath().getPathType());
    assertEquals(0, flyoverCount(selector.getPath()), "flyovers of the old route");

    enqueuePurchase(true);
    await(4, () -> flyoverCount(selector.getPath()) > 0);
    assertTrue(flyoverCount(selector.getPath()) > 0, "no second attempt within 4 s");
  }

  /**
   * An idle selector buys nothing for a new route, but still follows the superclass to it, without
   * flyovers. The next packet uses the new route and buys for it.
   */
  @Test
  void testRouteChangeFollowsWhileIdle() {
    // start(), not startPS(): only the mock control service knows both routes.
    nw.close();
    nw = MockNetwork2.start(MockNetwork2.Topology.TINY4, "ASff00_0_112");
    selector = newSelector(600, 20);
    int requests = enqueuePurchase();
    selector.open(REMOTE);
    Path first = selector.getPath(); // nothing sent
    swapped.set(true);
    selector.refresh();
    await(4, () -> selector.getPath() != first);
    assertFalse(sameRoute(first, selector.getPath()), "still on the old route");
    assertEquals(0, flyoverCount(selector.getPath()), "flyovers of the old route");
    assertEquals(requests, marketplace.getRequestCount(), "bought while idle");

    enqueuePurchase();
    send(); // the first packet on the new route
    await(4, () -> flyoverCount(selector.getPath()) > 0);
    assertTrue(flyoverCount(selector.getPath()) > 0, "no purchase for the new route");
  }

  /**
   * A renewal that falls due while the superclass has no SCION path buys nothing and does not count
   * as a purchase: when a path appears again, here on the other route, the selector buys for it. 10
   * s reservations renewed 7 s ahead are due 2 to 3 s after open().
   */
  @Test
  void testNoPathWhenRenewalIsDue() {
    // start(), not startPS(): only the mock control service knows both routes.
    nw.close();
    nw = MockNetwork2.start(MockNetwork2.Topology.TINY4, "ASff00_0_112");
    selector = newSelector(10, 7);
    int requests = enqueuePurchase();
    enqueuePurchase();
    enqueuePurchase(); // spare, so that a wrong purchase does not wait for an answer
    selector.open(REMOTE);
    Path first = send(); // the application sends, so a renewal is wanted
    noPaths.set(true);
    selector.refresh();
    assertNull(selector.getPath(), "a path although the superclass has none");
    TestUtil.sleep(3500); // the renewal falls due without a SCION path
    assertEquals(requests, marketplace.getRequestCount(), "bought without a path");

    swapped.set(true);
    noPaths.set(false);
    selector.refresh();
    await(4, () -> selector.getPath() != null);
    assertEquals(2 * requests, marketplace.getRequestCount(), "bought once a path appeared");
    assertFalse(HummingbirdPathSelector.sameRoute(first, selector.getPath()), "the new route");
  }

  /**
   * Expired flyovers are removed from the path. An idle selector then offers the path without
   * flyovers and buys nothing, also while the test looks at the path every 100 ms: only packets
   * count as sending. The next packet buys again. 10 s reservations that start 1 s back expire 8 to
   * 9 s after open().
   */
  @Test
  void testExpiredFlyoversAreRemoved() {
    selector = newSelector(10, 7);
    int requests = enqueuePurchase();
    enqueuePurchase();
    enqueuePurchase(); // spare, so that a wrong purchase does not wait for an answer
    selector.open(REMOTE);
    int ases = (requests - 1) / 2;
    TestUtil.sleep(3000); // nothing sent
    assertEquals(ases, flyoverCount(selector.getPath()), "removed before they expired");
    await(8, () -> flyoverCount(selector.getPath()) == 0);
    assertEquals(5, selector.getPath().getPathType());
    assertEquals(0, flyoverCount(selector.getPath()), "expired flyovers are still in the path");
    assertEquals(requests, marketplace.getRequestCount(), "no purchase while idle");

    send(); // one packet after the pause
    await(5, () -> flyoverCount(selector.getPath()) > 0);
    assertEquals(ases, flyoverCount(selector.getPath()), "bought again once sending");
    assertEquals(2 * requests, marketplace.getRequestCount());
  }

  /**
   * A purchase that finds no asset at any AS is no error: the selector sends without flyovers. It
   * asks again when reservations bought then would have been about to expire. 10 s reservations
   * renewed 7 s ahead are due 2 to 3 s after open().
   */
  @Test
  void testNothingToBuyAsksAgain() {
    selector = newSelector(10, 7);
    enqueueNoAssets();
    selector.open(REMOTE);
    assertEquals(5, selector.getPath().getPathType());
    assertEquals(0, flyoverCount(selector.getPath()), "flyovers without an asset");
    enqueuePurchase();
    send(); // the application sends, so the selector asks again
    await(5, () -> flyoverCount(selector.getPath()) > 0);
    assertTrue(flyoverCount(selector.getPath()) > 0, "never asked again");
  }

  /**
   * The factory's selectors buy with the factory's values: the flyovers last the 16 s it was given.
   * A wrong renewBefore fails in create(), not only when the channel makes the first selector.
   */
  @Test
  void testFactory() {
    FlyoverBuyer buyer = buyer();
    assertThrows(
        IllegalArgumentException.class,
        () -> HummingbirdPathSelector.Factory.create(PathPolicy.MIN_HOPS, buyer, 1000, 16, 15));
    PathSelectorFactory factory =
        HummingbirdPathSelector.Factory.create(PathPolicy.MIN_HOPS, buyer, 1000, 16, 4);
    selector =
        assertInstanceOf(
            HummingbirdPathSelector.class, factory.createPathSelector(Scion.defaultService()));
    enqueuePurchase();
    selector.open(REMOTE);
    HummingbirdPathRaw raw =
        HummingbirdPathRaw.create(ByteBuffer.wrap(selector.getPath().getRawPath()));
    assertTrue(raw.getHopField(0).isFlyover());
    assertEquals(16, raw.getHopField(0).getResDuration());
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

  /** A renewal needs time between buying and renewing: 0 < renewBefore < duration - 1. */
  @Test
  void testRenewBeforeChecked() {
    ScionService service = Scion.defaultService();
    assertThrows(
        IllegalArgumentException.class,
        () -> HummingbirdPathSelector.create(service, policy, null, 1000, 60, 0));
    assertThrows(
        IllegalArgumentException.class,
        () -> HummingbirdPathSelector.create(service, policy, null, 1000, 60, 59));
    HummingbirdPathSelector.create(service, policy, null, 1000, 60, 58).close();
  }

  /** A duration above 65535 s does not fit a flyover, so nothing could ever be bought for it. */
  @Test
  void testDurationChecked() {
    ScionService service = Scion.defaultService();
    assertThrows(
        IllegalArgumentException.class,
        () -> HummingbirdPathSelector.create(service, policy, null, 1000, 65536, 600));
    assertThrows(
        IllegalArgumentException.class,
        () -> HummingbirdPathSelector.Factory.create(policy, null, 1000, 65536, 600));
    HummingbirdPathSelector.create(service, policy, null, 1000, 65535, 600).close();
  }

  private static boolean sameRoute(Path a, Path b) {
    return HummingbirdPathSelector.sameRoute(a, b);
  }

  /** Flyovers in a Hummingbird path: each takes 5 lines instead of 3. */
  private static int flyoverCount(Path path) {
    HummingbirdPathRaw raw = HummingbirdPathRaw.create(ByteBuffer.wrap(path.getRawPath()));
    int lines = raw.getSegLen(0) + raw.getSegLen(1) + raw.getSegLen(2);
    return (lines - 3 * raw.getHopFieldCount()) / 2;
  }

  /** The window start a search asks for. */
  private static long startsAtLatest(RecordedRequest search) throws IOException {
    byte[] body = search.getBody().readByteArray();
    return Marketplace.SearchAssetsRequest.parseFrom(body).getStartsAtLatest().getSeconds();
  }

  /** Waits until done, at most the given seconds. The test asserts the result afterwards. */
  private static void await(int seconds, BooleanSupplier done) {
    for (int i = 0; i < 10 * seconds && !done.getAsBoolean(); i++) {
      TestUtil.sleep(100);
    }
  }

  /** One packet, as the channel writes it: the path's bytes into the header of the packet. */
  private Path send() {
    Path path = selector.getPath();
    path.writePath(ByteBuffer.allocate(1000), 200);
    return path;
  }

  /** A selector with the switchable policy and a buyer at the mock marketplace. */
  private HummingbirdPathSelector newSelector(int duration, int renewBefore) {
    return HummingbirdPathSelector.create(
        Scion.defaultService(), policy, buyer(), 1000, duration, renewBefore);
  }

  private FlyoverBuyer buyer() {
    MarketplaceClient client = new MarketplaceClient(marketplace.url("/").toString(), "test-jwt");
    return new FlyoverBuyer(client, 100000);
  }

  /** Answers for one purchase that finds nothing to buy: an empty search per AS. */
  private void enqueueNoAssets() {
    Path scionPath = PathPolicy.MIN_HOPS.filter(Scion.defaultService().getPaths(REMOTE)).get(0);
    int ases = scionPath.getMetadata().getInterfaces().size() / 2 + 1;
    for (int i = 0; i < ases; i++) {
      marketplace.enqueue(FlyoverBuyerTest.found());
    }
  }

  /** {@link #enqueuePurchase(boolean)} for a first attempt, which buys without looking. */
  private int enqueuePurchase() {
    return enqueuePurchase(false);
  }

  /**
   * Answers for one purchase on the path the selector picks: a search per AS, the purchase, a
   * redemption per AS. Reservation IDs count up, so every purchase gets new flyovers.
   *
   * @param retry whether the purchase is a retry, which first looks for what was paid: then no
   *     reservation and no own asset
   * @return the number of requests this purchase makes
   */
  private int enqueuePurchase(boolean retry) {
    Path scionPath = PathPolicy.MIN_HOPS.filter(Scion.defaultService().getPaths(REMOTE)).get(0);
    int ases = scionPath.getMetadata().getInterfaces().size() / 2 + 1;
    long stopsAt = System.currentTimeMillis() / 1000 + 3600;
    if (retry) {
      marketplace.enqueue(
          FlyoverBuyerTest.protoResponse(
              Marketplace.FetchReservationsResponse.getDefaultInstance()));
      marketplace.enqueue(FlyoverBuyerTest.found());
    }
    Marketplace.BuyAssetsResponse.Builder bought = Marketplace.BuyAssetsResponse.newBuilder();
    for (int i = 0; i < ases; i++) {
      marketplace.enqueue(FlyoverBuyerTest.found(FlyoverBuyerTest.asset(i, 1, 1, 0, stopsAt)));
      bought.addAssets(Marketplace.BoughtAsset.getDefaultInstance());
    }
    marketplace.enqueue(FlyoverBuyerTest.protoResponse(bought.build()));
    for (int i = 0; i < ases; i++) {
      marketplace.enqueue(FlyoverBuyerTest.redeemed(i, new byte[16]));
    }
    return retry ? 2 * ases + 3 : 2 * ases + 1;
  }
}
