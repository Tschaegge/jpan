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
import static org.scion.jpan.testutil.TestUtil.fromHex;

import com.google.protobuf.MessageLite;
import com.google.protobuf.Timestamp;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Arrays;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okio.Buffer;
import okio.ByteString;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.scion.jpan.PackageVisibilityHelper;
import org.scion.jpan.Path;
import org.scion.jpan.PathMetadata;
import org.scion.jpan.ScionUtil;
import org.scion.jpan.proto.hummingbird.Marketplace;

/**
 * Tests {@link FlyoverBuyer#buyPath} against a mock marketplace. {@link MarketplaceClientTest}
 * tests the wire format of each call.
 */
class FlyoverBuyerTest {

  private static final long IA_112 = ScionUtil.parseIA("1-ff00:0:112");
  private static final long IA_110 = ScionUtil.parseIA("1-ff00:0:110");
  private static final long IA_111 = ScionUtil.parseIA("1-ff00:0:111");
  private static final long START = 1793710861L;
  private static final int RES_ID = 100;

  /** An invented path through three ASes in one segment, with hop fields 0>1, 2>3 and 4>0. */
  private static final String ONE_SEGMENT_PATH =
      "00003000010000006a7f08be003f00000001000000000000003f00020003000000000000"
          + "003f00040000000000000000";

  private final MockWebServer server = new MockWebServer();

  @AfterEach
  void afterEach() throws IOException {
    server.shutdown();
  }

  /** Buys the tiny4 path. AS 110 has two hop fields, and only the first gets a flyover (A.5). */
  @Test
  void testBuyPath() throws Exception {
    Path path = tiny4();
    Flyover[] flyovers = buyPath(path, 3);

    assertSearch(IA_112, 0, 1);
    assertSearch(IA_110, 2, 1);
    assertSearch(IA_111, 41, 0);
    Marketplace.BuyAssetsRequest buy =
        Marketplace.BuyAssetsRequest.parseFrom(server.takeRequest().getBody().readByteArray());
    assertEquals(3, buy.getAssetsCount());
    assertEquals(100000, buy.getMaxPrice()); // per purchase, not per flyover
    assertEquals(RES_ID, flyovers[0].getResID());
    assertEquals(RES_ID + 1, flyovers[1].getResID());
    assertNull(flyovers[2]);
    assertEquals(RES_ID + 2, flyovers[3].getResID());
    for (int n = 0; n < 3; n++) { // redemption n uses the n-th bought asset
      Marketplace.RedeemAssetRequest redeem =
          Marketplace.RedeemAssetRequest.parseFrom(server.takeRequest().getBody().readByteArray());
      assertEquals(boughtId(n), redeem.getIfPairAssetId());
    }
    // The other fields come from the redemption and the order.
    assertEquals(276, flyovers[0].getBw());
    assertEquals(START, flyovers[0].getStartTime());
    assertEquals(10, flyovers[0].getDuration());
    assertArrayEquals(new byte[16], flyovers[0].getAk());
    // Throws if a flyover is in the wrong slot.
    new HummingbirdRequestPath(path, flyovers);
  }

  /** In one segment, the third AS is in slot 2 but in metadata entry 3. On tiny4, both are 3. */
  @Test
  void testBuyPathOneSegment() throws Exception {
    buyPath(path(fromHex(ONE_SEGMENT_PATH), IA_112, 1, IA_110, 2, IA_110, 3, IA_111, 4), 3);
    assertSearch(IA_112, 0, 1);
    assertSearch(IA_110, 2, 3);
    assertSearch(IA_111, 4, 0);
  }

  /** A destination in the local AS needs no flyovers, so the marketplace is not called. */
  @Test
  void testBuyPathLocal() throws IOException {
    Path local =
        PackageVisibilityHelper.createDummyPath(
            IA_112,
            IA_112,
            new byte[] {127, 0, 0, 1},
            8080,
            new byte[0],
            new InetSocketAddress("127.0.0.1", 31000));
    Flyover[] flyovers = buyer().buyPath(local, 1000, START, 10);
    assertEquals(0, flyovers.length);
    assertEquals(0, server.getRequestCount());
  }

  /** Skips AS 110, which has no fitting asset. The flyover of AS 111 must still land in slot 3. */
  @Test
  void testBuyPathPartial() throws Exception {
    server.enqueue(found(asset(0, 1, 10, 0, START + 3600)));
    server.enqueue(found());
    server.enqueue(found(asset(2, 1, 10, 0, START + 3600)));
    enqueuePurchase(2);
    Path path = tiny4();
    Flyover[] flyovers = buyer().buyPath(path, 1000, START, 10);

    assertSearch(IA_112, 0, 1);
    assertSearch(IA_110, 2, 1);
    assertSearch(IA_111, 41, 0);
    Marketplace.BuyAssetsRequest buy =
        Marketplace.BuyAssetsRequest.parseFrom(server.takeRequest().getBody().readByteArray());
    assertEquals(2, buy.getAssetsCount());
    assertEquals(RES_ID, flyovers[0].getResID());
    assertNull(flyovers[1]);
    assertNull(flyovers[2]);
    assertEquals(RES_ID + 1, flyovers[3].getResID());
    // Throws if a flyover is in the wrong slot.
    new HummingbirdRequestPath(path, flyovers);
  }

  /** Buys nothing if no AS has a fitting asset. */
  @Test
  void testBuyPathNobodySells() throws Exception {
    for (int i = 0; i < 3; i++) {
      server.enqueue(found());
    }
    Flyover[] flyovers = buyer().buyPath(tiny4(), 1000, START, 10);
    assertArrayEquals(new Flyover[4], flyovers);
    assertEquals(3, server.getRequestCount()); // only the searches
  }

  /**
   * Picks the cheapest asset after rounding the duration up to the granularity and the bandwidth up
   * to the asset's minimum. Each other asset would win under one wrong rule: asset 2 if only the
   * unit price counts, asset 3 without checking the end, asset 4 without the minimum bandwidth.
   */
  @Test
  void testBuyCheapest() throws Exception {
    server.enqueue(
        found(
            asset(1, 2, 10, 1200, START + 3600),
            asset(2, 1, 30, 1700, START + 3600),
            asset(3, 1, 10, 0, START + 15),
            asset(4, 1, 10, 2500, START + 3600)));
    server.enqueue(found(asset(5, 1, 10, 0, START + 3600)));
    server.enqueue(found(asset(6, 1, 10, 0, START + 3600)));
    enqueuePurchase(3);

    Flyover[] flyovers = buyer().buyPath(tiny4(), 1000, START, 15);
    assertEquals(20, flyovers[0].getDuration()); // rounded up to the granularity
    for (int i = 0; i < 3; i++) {
      server.takeRequest(); // the searches
    }
    Marketplace.BuyAsset order =
        Marketplace.BuyAssetsRequest.parseFrom(server.takeRequest().getBody().readByteArray())
            .getAssets(0);
    assertEquals(asset(1, 2, 10, 1200, START + 3600).getAssetId(), order.getAssetId());
    assertEquals(1200, order.getBandwidthExact());
    assertEquals(START + 20, order.getStopsAtExactly().getSeconds());
  }

  /**
   * Skips assets whose maxima are below the order, which asks for 20 s and at least 1000 kbit/s.
   * Asset 1 sits exactly at both maxima and is bought. Each other asset would win under one wrong
   * rule: asset 2 without the duration check or with the requested 15 s, asset 3 without the
   * bandwidth check, asset 4 with the requested bandwidth instead of its minimum.
   */
  @Test
  void testBuyWithinMaxima() throws Exception {
    server.enqueue(
        found(
            withMaxima(asset(1, 2, 10, 0, START + 3600), 1000, 20),
            withMaxima(asset(2, 1, 10, 0, START + 3600), 1000, 19),
            withMaxima(asset(3, 1, 10, 0, START + 3600), 999, 20),
            withMaxima(asset(4, 1, 10, 1500, START + 3600), 1200, 20)));
    server.enqueue(found(asset(5, 1, 10, 0, START + 3600)));
    server.enqueue(found(asset(6, 1, 10, 0, START + 3600)));
    enqueuePurchase(3);

    buyer().buyPath(tiny4(), 1000, START, 15);
    for (int i = 0; i < 3; i++) {
      server.takeRequest(); // the searches
    }
    Marketplace.BuyAsset order =
        Marketplace.BuyAssetsRequest.parseFrom(server.takeRequest().getBody().readByteArray())
            .getAssets(0);
    assertEquals(asset(1, 2, 10, 0, START + 3600).getAssetId(), order.getAssetId());
  }

  /** Returns Long.MAX_VALUE instead of a wrapped price, and 0 if a factor is 0. */
  @Test
  void testPriceOverflow() {
    Marketplace.SearchAsset max = Marketplace.SearchAsset.newBuilder().setPrice(-1).build();
    Marketplace.SearchAsset half = Marketplace.SearchAsset.newBuilder().setPrice(1 << 31).build();
    Marketplace.SearchAsset free = Marketplace.SearchAsset.newBuilder().setPrice(0).build();
    assertEquals(Long.MAX_VALUE, FlyoverBuyer.price(max, 0xFFFFFFFFL, 1)); // first product
    assertEquals(Long.MAX_VALUE, FlyoverBuyer.price(half, 1L << 31, 2)); // second product
    assertEquals(1L << 62, FlyoverBuyer.price(half, 1L << 31, 1)); // largest without overflow
    assertEquals(0, FlyoverBuyer.price(free, 0xFFFFFFFFL, 0xFFFFFFFFL));
    assertEquals(0, FlyoverBuyer.price(max, 0, 0xFFFFFFFFL));
    assertEquals(0, FlyoverBuyer.price(max, 0xFFFFFFFFL, 0));
  }

  /** A reservation that does not fit into a flyover is rejected. */
  @Test
  void testBuyPathUnusableReservation() throws Exception {
    for (int i = 0; i < 3; i++) {
      server.enqueue(found(asset(i, 1, 10, 0, START + 3600)));
    }
    server.enqueue(protoResponse(bought(3)));
    server.enqueue(redeemed(RES_ID, new byte[15]));
    FlyoverBuyer buyer = buyer();
    Path path = tiny4();
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> buyer.buyPath(path, 1000, START, 10));
    assertEquals("ak must be 16 bytes", e.getMessage());
  }

  /**
   * A retry takes the reservations of an earlier attempt and buys nothing: only the two lookups.
   * The marketplace returns every reservation of the account that covers the window, so the others
   * come back too; each differs from the one wanted in one point and stands in front of it.
   */
  @Test
  void testLookFirstReservations() throws Exception {
    server.enqueue(
        protoResponse(
            Marketplace.FetchReservationsResponse.newBuilder()
                .addReservations(reservation(1, IA_112, 0, 1, START - 1)) // started earlier
                .addReservations(reservation(2, IA_111, 0, 1, START)) // another AS
                .addReservations(reservation(3, IA_112, 0, 1, START))
                .addReservations(reservation(4, IA_110, 3, 1, START)) // another ingress
                .addReservations(reservation(5, IA_110, 2, 3, START)) // another egress
                .addReservations(reservation(6, IA_110, 2, 1, START))
                .addReservations(reservation(7, IA_111, 41, 0, START))
                .build()));
    server.enqueue(found()); // no own asset
    Path path = tiny4();
    Flyover[] flyovers = buyer().buyPath(path, 1000, START, 10, true);

    assertEquals(2, server.getRequestCount());
    Marketplace.FetchReservationsRequest fetch =
        Marketplace.FetchReservationsRequest.parseFrom(
            server.takeRequest().getBody().readByteArray());
    assertEquals(START, fetch.getStartsAt().getSeconds());
    assertOwnedSearch();
    assertEquals(3, flyovers[0].getResID());
    assertEquals(6, flyovers[1].getResID());
    assertEquals(7, flyovers[3].getResID());
    // The rest of a flyover comes from the reservation.
    assertEquals(276, flyovers[0].getBw());
    assertEquals(START, flyovers[0].getStartTime());
    assertEquals(20, flyovers[0].getDuration());
    assertArrayEquals(KEY, flyovers[0].getAk());
    new HummingbirdRequestPath(path, flyovers);
  }

  /**
   * A purchase whose answer got lost: the retry redeems the assets it bought instead of buying them
   * again. AS 110 has a reservation already. AS 112 owns the asset of the lost purchase. AS 111
   * owns no fitting asset, so its flyover is bought. One search returns every own asset of the
   * account that covers the window; the comments say why the others do not fit.
   */
  @Test
  void testLookFirstOwnedAssets() throws Exception {
    server.enqueue(
        protoResponse(
            Marketplace.FetchReservationsResponse.newBuilder()
                .addReservations(reservation(3, IA_110, 2, 1, START))
                .build()));
    server.enqueue(
        found(
            owned(31, IA_112, 0, 1, START - 1), // started earlier
            owned(32, IA_111, 0, 1, START), // another AS
            owned(33, IA_112, 2, 1, START), // another ingress
            owned(34, IA_112, 0, 2, START), // another egress
            owned(35, IA_112, 0, 1, START).toBuilder().clearIfIdIngress().build(), // no ingress
            owned(30, IA_112, 0, 1, START),
            owned(36, IA_111, 41, 0, START).toBuilder().clearIfIdEgress().build())); // no egress
    server.enqueue(redeemed(RES_ID, new byte[16])); // asset 30, redeemed where it is found
    server.enqueue(found(asset(5, 1, 10, 0, START + 3600))); // the search at AS 111
    server.enqueue(protoResponse(bought(1)));
    server.enqueue(redeemed(RES_ID + 1, new byte[16]));
    Path path = tiny4();
    Flyover[] flyovers = buyer().buyPath(path, 1000, START, 10, true);

    assertEquals(
        "/proto.hummingbird.v1.MarketplaceService/FetchReservations",
        server.takeRequest().getPath());
    assertOwnedSearch();
    Marketplace.RedeemAssetRequest redeem =
        Marketplace.RedeemAssetRequest.parseFrom(server.takeRequest().getBody().readByteArray());
    assertEquals(30, redeem.getIfPairAssetId().byteAt(0));
    assertSearch(IA_111, 41, 0);
    Marketplace.BuyAssetsRequest buy =
        Marketplace.BuyAssetsRequest.parseFrom(server.takeRequest().getBody().readByteArray());
    assertEquals(1, buy.getAssetsCount());
    assertEquals(5, buy.getAssets(0).getAssetId().byteAt(0));

    assertEquals(RES_ID, flyovers[0].getResID());
    assertEquals(20, flyovers[0].getDuration()); // the window the asset was bought for
    assertEquals(3, flyovers[1].getResID());
    assertEquals(RES_ID + 1, flyovers[3].getResID());
    new HummingbirdRequestPath(path, flyovers);
  }

  /** If a lookup fails, the retry cannot know what was paid, so it buys nothing. */
  @Test
  void testLookFirstFails() throws Exception {
    server.enqueue(protoResponse(Marketplace.FetchReservationsResponse.getDefaultInstance()));
    server.enqueue(new MockResponse().setResponseCode(503).setBody("{\"code\":\"unavailable\"}"));
    FlyoverBuyer buyer = buyer();
    Path path = tiny4();
    assertThrows(IOException.class, () -> buyer.buyPath(path, 1000, START, 10, true));
    assertEquals(2, server.getRequestCount()); // FetchReservations and the own assets
  }

  private static final byte[] KEY = fromHex("000102030405060708090a0b0c0d0e0f");

  /** Returns a reservation of the account at 1000 kbit/s that lasts 20 s, with KEY. */
  private static Marketplace.Reservation reservation(
      int resId, long isdAs, int ingress, int egress, long start) {
    return Marketplace.Reservation.newBuilder()
        .setReservationId(resId)
        .setIa(isdAs)
        .setIngressId(ingress)
        .setEgressId(egress)
        .setBandwidth(1004) // rounded up by the AS
        .setDataplaneEncoding(276)
        .setStartsAt(Timestamp.newBuilder().setSeconds(start))
        .setStopsAt(Timestamp.newBuilder().setSeconds(start + 20))
        .setAuthenticationKey(com.google.protobuf.ByteString.copyFrom(KEY))
        .build();
  }

  /** Returns an asset that the account bought for 20 s of 1000 kbit/s and has not redeemed. */
  private static Marketplace.SearchAsset owned(
      int id, long isdAs, int ingress, int egress, long start) {
    return Marketplace.SearchAsset.newBuilder()
        .setAssetId(com.google.protobuf.ByteString.copyFrom(new byte[] {(byte) id}))
        .setIa(isdAs)
        .setIfIdIngress(ingress)
        .setIfIdEgress(egress)
        .setBandwidth(1000)
        .setStartsAt(Timestamp.newBuilder().setSeconds(start))
        .setStopsAt(Timestamp.newBuilder().setSeconds(start + 20))
        .build();
  }

  /** Returns the tiny4 path 112 -> 110 -> 111 with the interfaces from the control service. */
  private static Path tiny4() {
    return path(HummingbirdRequestPathTest.TINY4_PATH, IA_112, 1, IA_110, 2, IA_110, 1, IA_111, 41);
  }

  /** Returns a request path whose metadata has the given (ISD-AS, interface ID) pairs. */
  static Path path(byte[] raw, long... isdAsAndId) {
    PathMetadata.Builder metadata = PathMetadata.newBuilder().setRaw(raw.clone());
    for (int i = 0; i < isdAsAndId.length; i += 2) {
      metadata.addInterfaces(PathMetadata.PathInterface.create(isdAsAndId[i], isdAsAndId[i + 1]));
    }
    InetSocketAddress dst = new InetSocketAddress(InetAddress.getLoopbackAddress(), 8080);
    return PackageVisibilityHelper.createRequestPath(metadata.build(), dst);
  }

  /** Buys a path of n ASes. Flyover i gets the reservation ID RES_ID + i. */
  private Flyover[] buyPath(Path path, int n) throws IOException {
    for (int i = 0; i < n; i++) {
      server.enqueue(found(asset(i, 1, 10, 0, START + 3600)));
    }
    enqueuePurchase(n);
    return buyer().buyPath(path, 1000, START, 10);
  }

  /** Queues the answers to a purchase of n assets and to their n redemptions. */
  private void enqueuePurchase(int n) {
    server.enqueue(protoResponse(bought(n)));
    for (int i = 0; i < n; i++) {
      server.enqueue(redeemed(RES_ID + i, new byte[16]));
    }
  }

  /** Returns the answer to a purchase of n assets, with the IDs from {@link #boughtId}. */
  private static Marketplace.BuyAssetsResponse bought(int n) {
    Marketplace.BuyAssetsResponse.Builder bought = Marketplace.BuyAssetsResponse.newBuilder();
    for (int i = 0; i < n; i++) {
      bought.addAssets(Marketplace.BoughtAsset.newBuilder().setAssetId(boughtId(i)));
    }
    return bought.build();
  }

  /**
   * Returns an asset like those on tiny4: 1 Gbit/s, sold for at least 10 s and at most a day, valid
   * until stopsAt.
   */
  static Marketplace.SearchAsset asset(
      int id, int price, int granularity, int bandwidthMin, long stopsAt) {
    return Marketplace.SearchAsset.newBuilder()
        .setAssetId(com.google.protobuf.ByteString.copyFrom(new byte[] {(byte) id}))
        .setBandwidth(1000000)
        .setBandwidthMin(bandwidthMin)
        .setBandwidthMax(1000000)
        .setTimeGranularity(granularity)
        .setTimeMinDuration(10)
        .setTimeMaxDuration(86400)
        .setStopsAt(Timestamp.newBuilder().setSeconds(stopsAt))
        .setPrice(price)
        .build();
  }

  /** Returns the asset with other maxima, in kbit/s and seconds. */
  private static Marketplace.SearchAsset withMaxima(
      Marketplace.SearchAsset asset, int bandwidthMax, int timeMaxDuration) {
    return asset.toBuilder()
        .setBandwidthMax(bandwidthMax)
        .setTimeMaxDuration(timeMaxDuration)
        .build();
  }

  static MockResponse found(Marketplace.SearchAsset... assets) {
    return protoResponse(
        Marketplace.SearchAssetsResponse.newBuilder().addAllAssets(Arrays.asList(assets)).build());
  }

  /** Returns the ID of the n-th bought asset, 20 + n, which differs from every search ID. */
  private static com.google.protobuf.ByteString boughtId(int n) {
    return com.google.protobuf.ByteString.copyFrom(new byte[] {(byte) (20 + n)});
  }

  static MockResponse redeemed(int resId, byte[] key) {
    return protoResponse(
        Marketplace.RedeemAssetResponse.newBuilder()
            .setAuthenticationKey(com.google.protobuf.ByteString.copyFrom(key))
            .setReservationId(resId)
            .setBwDataplaneEncoding(276) // 1000 kbit/s, as captured on tiny4
            .build());
  }

  /** The next request is a search for assets for sale: buyPath without lookFirst never looks. */
  private void assertSearch(long isdAs, int ingress, int egress) throws Exception {
    Marketplace.SearchAssetsRequest search = takeSearch();
    assertFalse(search.getOwned());
    assertEquals(ScionUtil.toStringIA(isdAs), ScionUtil.toStringIA(search.getIa()));
    assertEquals(ingress + ">" + egress, search.getIfIdIngress() + ">" + search.getIfIdEgress());
  }

  /** The next request is the search for own assets, one for all ASes. */
  private void assertOwnedSearch() throws Exception {
    Marketplace.SearchAssetsRequest search = takeSearch();
    assertTrue(search.getOwned());
    assertFalse(search.hasIa() || search.hasIfIdIngress() || search.hasIfIdEgress());
  }

  private Marketplace.SearchAssetsRequest takeSearch() throws Exception {
    RecordedRequest request = server.takeRequest();
    assertEquals("/proto.hummingbird.v1.MarketplaceService/SearchAssets", request.getPath());
    return Marketplace.SearchAssetsRequest.parseFrom(request.getBody().readByteArray());
  }

  /** Returns a buyer that uses plain HTTP. MarketplaceClientTest tests TLS. */
  private FlyoverBuyer buyer() throws IOException {
    server.start();
    MarketplaceClient client = new MarketplaceClient(server.url("/").toString(), "test-jwt");
    return new FlyoverBuyer(client, 100000);
  }

  private static MockResponse protoResponse(String hex) {
    return new MockResponse()
        .addHeader("Content-Type", "application/proto")
        .setBody(new Buffer().write(ByteString.decodeHex(hex)));
  }

  static MockResponse protoResponse(MessageLite message) {
    return protoResponse(ByteString.of(message.toByteArray()).hex());
  }
}
