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

import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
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
import org.scion.jpan.selectors.PathSelector;
import org.scion.jpan.testutil.MockNetwork2;

/**
 * Tests {@link HummingbirdPathSelector} in AS 112 of the mock tiny4 network. The marketplace is a
 * {@link FakeBuyer}, and the test sets the clock.
 *
 * <p>The selector asks for 9 s and gets a little more: what it buys in second 0 lasts to second 10.
 * It renews 4 s before the end, so in second 6.
 */
class HummingbirdPathSelectorTest {

  private static final ScionSocketAddress AS_111 = host("1-ff00:0:111", 1);
  private static final ScionSocketAddress AS_112 = host("1-ff00:0:112", 1);

  // What the path lookup finds. AS 112 has two links to AS 110, so there are two routes to AS 111.
  private static final PathPolicy ROUTE_A = paths -> paths.subList(0, 1);
  private static final PathPolicy ROUTE_B = paths -> paths.subList(1, 2);
  private static final PathPolicy ROUTE_A_NEW_BYTES =
      paths -> Collections.singletonList(withNewBytes(paths.get(0)));
  private static final PathPolicy NO_PATH = paths -> Collections.emptyList();
  private static final PathPolicy LOOKUP_FAILS =
      paths -> {
        throw new ScionRuntimeException("down");
      };

  private int second;
  private final FakeBuyer buyer = new FakeBuyer();
  private MockNetwork2 network;
  private HummingbirdPathSelector selector;

  @BeforeEach
  void beforeEach() {
    // start(), not startPS(): only the mock control service knows both routes.
    network = MockNetwork2.start(MockNetwork2.Topology.TINY4, "ASff00_0_112");
    selector =
        new HummingbirdPathSelector(Scion.defaultService(), ROUTE_A, buyer, 1000, 9, 4) {
          @Override
          long now() {
            return 1000 + second;
          }
        };
  }

  @AfterEach
  void afterEach() {
    network.close(); // This must come first, or the next test hangs.
    selector.close();
  }

  @Test
  void buysInOpenAndRenewsOnlyWhileSending() {
    selector.open(AS_111);
    assertPath("A, bought at 0");
    sendFor(7);
    assertPath("A, bought at 6");
    second = 30; // No packet since second 7.
    sendFor(1);
    assertAsked("A at 0", "A at 6", "A at 31");
  }

  /** The packet that starts the purchase does not wait for it, and neither do the next ones. */
  @Test
  void usesTheOldFlyoversDuringARenewal() {
    selector.open(AS_111);
    Path old = selector.getPath();
    buyer.during =
        () -> {
          second++; // The purchase takes 1 s.
          assertSame(old, selector.getPath());
        };
    second = 6;
    assertPath("A, bought at 0"); // This packet starts the renewal.
    assertPath("A, bought at 7");
    assertAsked("A at 0", "A at 6");
  }

  @Test
  void keepsFlyoversUntilTheyExpireIfTheRenewalFails() {
    selector.open(AS_111);
    buyer.down = true;
    sendFor(9);
    assertPath("A, bought at 0");
    sendFor(1);
    assertPath("A, best effort");
  }

  /**
   * The first pause is 1 s, also after a success. It doubles every time, up to one duration. A
   * retry keeps the window until half of it is over.
   */
  @Test
  void triesAgainAfterAPauseIfThePurchaseFails() {
    buyer.down = true;
    selector.open(AS_111);
    sendFor(23);
    buyer.down = false;
    sendFor(1); // It buys in second 24.
    buyer.down = true;
    sendFor(7);
    assertAsked(
        "A at 0",
        "A at 1 like at 0",
        "A at 3",
        "A at 7",
        "A at 15",
        "A at 24",
        "A at 30",
        "A at 31 like at 30");
  }

  @Test
  void waitsForTheNextRenewalIfNothingIsForSale() {
    buyer.empty = true;
    selector.open(AS_111);
    sendFor(5);
    assertAsked("A at 0", "A at 5");
    assertNotNull(selector.getPath()); // Packets still go, but best effort.
  }

  @Test
  void usesFlyoversOnlyOnTheirRoute() {
    selector.open(AS_111);
    buyer.during = () -> change(ROUTE_B);
    sendFor(6);
    assertPath("B, best effort");
    sendFor(1); // At most one purchase per second.
    assertPath("B, bought at 7");
  }

  /** A lookup can find no path for a while, and new bytes for the same route. */
  @Test
  void keepsFlyoversWhenTheirRouteIsLookedUpAgain() {
    selector.open(AS_111);
    Path old = selector.getPath();
    change(NO_PATH);
    assertNull(selector.getPath());
    change(ROUTE_A_NEW_BYTES);
    assertPath("A, bought at 0");
    assertNotEquals(old, selector.getPath());
  }

  /** A path lookup locks the selector and can take seconds. */
  @Test
  void sendsDuringAPathLookup() {
    selector.open(AS_111);
    change(
        paths -> {
          assertTimeoutPreemptively(Duration.ofSeconds(5), selector::getPath);
          return paths;
        });
  }

  @Test
  void canBeOpenedAgainIfTheLookupFails() {
    selector.setPathPolicy(LOOKUP_FAILS);
    assertThrows(ScionRuntimeException.class, () -> selector.open(AS_111));
    selector.setPathPolicy(ROUTE_A);
    selector.open(AS_111);
    assertPath("A, bought at 0");
  }

  /**
   * The pause ends with the connection, but the next purchase still looks for what is paid. The
   * flyovers are valid for every host in their AS.
   */
  @Test
  void canBeReopened() {
    buyer.down = true;
    selector.open(AS_111);
    selector.close();
    buyer.down = false;
    selector.open(AS_111); // It buys at once.
    selector.close();
    second = 3;
    selector.open(host("1-ff00:0:111", 2));
    assertPath("A, bought at 0");
    assertEquals(2, selector.getPath().getRemotePort());
    assertAsked("A at 0", "A at 0 like at 0");
  }

  @Test
  void usesTheEmptyPathInsideTheOwnAs() {
    selector.open(AS_112);
    assertPath("own AS, best effort");
    assertAsked();
  }

  /** ResDuration has 16 bits. A renewal must come before the end, but not at once. */
  @Test
  void rejectsTimesThatDoNotFit() {
    create(65535, 1);
    assertThrows(IllegalArgumentException.class, () -> create(65536, 600));
    assertThrows(IllegalArgumentException.class, () -> create(60, 0));
    assertThrows(IllegalArgumentException.class, () -> create(60, 59));
  }

  /** Uses the real clock. */
  @Test
  void theFactoryPassesItsValuesOn() {
    PathSelector created =
        HummingbirdPathSelector.Factory.create(ROUTE_B, buyer, 1000, 9, 4)
            .createPathSelector(Scion.defaultService());
    selector = (HummingbirdPathSelector) created;
    selector.open(AS_111);
    assertPath("B, bought at 0");
  }

  /** Changes what the path lookup finds, and looks again. */
  private void change(PathPolicy found) {
    selector.setPathPolicy(found);
    selector.refresh();
  }

  /** Asks once per second for the path of a packet, and waits for the purchase it may start. */
  private void sendFor(int seconds) {
    for (int i = 0; i < seconds; i++) {
      second++;
      selector.getPath();
      assertDoesNotThrow(() -> selector.purchase.join());
    }
  }

  /**
   * Checks the path of the next packet, e.g. "A, bought at 6": route A, flyovers of second 6. If
   * the packet starts a purchase, it has ended when this method returns.
   */
  private void assertPath(String expected) {
    Path path = selector.getPath();
    assertDoesNotThrow(() -> selector.purchase.join());
    String flyovers = "best effort";
    if (path instanceof HummingbirdRequestPath) {
      // ResID of the first flyover: 22 bits from byte 40 on. FakeBuyer puts the second there.
      flyovers = "bought at " + (ByteBuffer.wrap(path.getRawPath()).getInt(40) >>> 10);
    }
    assertEquals(expected, route(path) + ", " + flyovers);
  }

  /**
   * Checks all calls of the buyer so far, e.g. "A at 6": for route A in second 6. A retry looks
   * first, e.g. "A at 7 like at 6": in second 7 for the window of second 6.
   */
  private void assertAsked(String... expected) {
    assertEquals(Arrays.asList(expected), buyer.asked);
  }

  private void create(int duration, int renewBefore) {
    HummingbirdPathSelector.create(
        Scion.defaultService(), ROUTE_A, buyer, 1000, duration, renewBefore);
  }

  private static ScionSocketAddress host(String isdAs, int port) {
    InetAddress localhost = InetAddress.getLoopbackAddress();
    return ScionSocketAddress.from(ScionUtil.parseIA(isdAs), localhost, port);
  }

  /** Names the route of a path: A uses interface 1 of AS 112, B uses interface 11. */
  private static String route(Path path) {
    List<PathMetadata.PathInterface> interfaces = path.getMetadata().getInterfaces();
    if (interfaces.isEmpty()) {
      return "own AS";
    }
    return interfaces.get(0).getId() == 1 ? "A" : "B";
  }

  /** Copies a path with another last MAC byte, as after a segment renewal. */
  private static Path withNewBytes(Path path) {
    byte[] raw = path.getRawPath().clone();
    raw[raw.length - 1] ^= 0x55;
    PathMetadata metadata = PathMetadata.newBuilder().from(path.getMetadata()).setRaw(raw).build();
    return PackageVisibilityHelper.createRequestPath(metadata, path.getRemoteSocketAddress());
  }

  /**
   * Sells flyovers for two of the three ASes, or nothing, or fails. They start 1 s before the
   * purchase and last 2 s or 3 s longer than asked for. So the first of the flyovers for 9 s
   * expires 10 s after the purchase.
   */
  private class FakeBuyer extends FlyoverBuyer {

    final List<String> asked = new ArrayList<>();
    boolean down; // The marketplace fails.
    boolean empty; // Nothing is for sale.
    Runnable during = () -> {}; // This runs during each purchase.

    FakeBuyer() {
      super(null, 0);
    }

    @Override
    Flyover[] buyPath(Path path, int bandwidth, long from, int duration, boolean lookFirst) {
      assertEquals(1000, bandwidth);
      long window = from - 999; // The windows start 1 s before the purchase.
      asked.add(route(path) + " at " + second + (lookFirst ? " like at " + window : ""));
      // This fails if it waits for a lock.
      assertTimeoutPreemptively(Duration.ofSeconds(5), during::run);
      if (down) {
        throw new IllegalStateException("down");
      }
      if (empty) {
        return new Flyover[4]; // There is one per hop field, and all are null.
      }
      List<PathMetadata.PathInterface> interfaces = path.getMetadata().getInterfaces();
      int[] id = interfaces.stream().mapToInt(i -> (int) i.getId()).toArray();
      byte[] key = new byte[16];
      return new Flyover[] {
        new Flyover(0, id[0], second, 1, from, duration + 3, key),
        new Flyover(id[1], id[2], second, 1, from, duration + 2, key),
        null, // This is the second hop field of the same AS.
        null
      };
    }
  }
}
