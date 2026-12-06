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

import java.io.IOException;
import java.net.InetAddress;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLException;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import okhttp3.tls.HandshakeCertificates;
import okhttp3.tls.HeldCertificate;
import okio.Buffer;
import okio.ByteString;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.scion.jpan.ScionUtil;
import org.scion.jpan.proto.hummingbird.Marketplace;

/**
 * Tests {@link MarketplaceClient} against a mock of the tiny4 test marketplace. The mock has a
 * self-signed certificate for marketplace.local and answers with protobuf on success and JSON on
 * error.
 */
class MarketplaceClientTest {

  private static final HeldCertificate MARKETPLACE_CERT = certificate();

  private final MockWebServer server = new MockWebServer();

  @AfterEach
  void afterEach() throws IOException {
    server.shutdown();
  }

  /** Asset 15, which testBuyAssets bought on tiny4. */
  private static final com.google.protobuf.ByteString ASSET_15 =
      com.google.protobuf.ByteString.copyFrom(fromHex("000000000000000f"));

  /**
   * A search request captured with curl on tiny4: AS 112, interfaces (0, 1), 10 s of 1000 kbit/s.
   * Ingress 0 must be on the wire, as "18 00".
   */
  private static final String SEARCH_REQUEST =
      "109282808080e07f1800200128e807320608968ba7d7063a0608a08ba7d706";

  /**
   * Sends the same search as curl and parses an answer captured on tiny4: one asset, 1 Gbit/s,
   * valid for 100 days.
   */
  @Test
  void testSearchAssets() throws Exception {
    String captured =
        "0a3a0a080000000000000009109282808080e07f1800200128c0843d300a38c0843d420608fd93edd606"
            + "4a0608fdbffcda06500a580a6080a3056801";
    start(MARKETPLACE_CERT);
    server.enqueue(protoResponse(captured));
    long ia112 = ScionUtil.parseIA("1-ff00:0:112");

    List<Marketplace.SearchAsset> assets =
        client(MARKETPLACE_CERT).searchAssets(ia112, 0, 1, 1000, 1793705366L, 10);
    assertEquals(1, assets.size());
    assertEquals(ia112, assets.get(0).getIa());
    assertEquals(1000000, assets.get(0).getBandwidth());

    RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
    assertEquals("/proto.hummingbird.v1.MarketplaceService/SearchAssets", request.getPath());
    assertArrayEquals(
        fromHex(SEARCH_REQUEST), request.getBody().readByteArray()); // the same as curl
  }

  /** A purchase request captured with curl on tiny4: 10 s of 1000 kbit/s from asset 14. */
  private static final String BUY_REQUEST =
      "0a1d0a08000000000000000e120608cad7a6d7061a0608d4d7a6d70620e80710a08d06";

  /** Sends BUY_REQUEST like curl and parses the captured answer: asset 15, cost 10109. */
  @Test
  void testBuyAssets() throws Exception {
    start(MARKETPLACE_CERT);
    server.enqueue(protoResponse("0a0a0a08000000000000000f10fd4e"));
    Marketplace.BuyAssetsRequest order =
        Marketplace.BuyAssetsRequest.parseFrom(fromHex(BUY_REQUEST));

    Marketplace.BuyAssetsResponse bought =
        client(MARKETPLACE_CERT).buyAssets(order.getAssetsList(), order.getMaxPrice());
    assertEquals(15, bought.getAssets(0).getAssetId().byteAt(7));
    assertEquals(10109, bought.getCost());

    RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
    assertEquals("/proto.hummingbird.v1.MarketplaceService/BuyAssets", request.getPath());
    assertArrayEquals(fromHex(BUY_REQUEST), request.getBody().readByteArray()); // the same as curl
  }

  /** An answer without asset IDs, such as an empty body from a proxy, causes an IOException. */
  @Test
  void testBuyAssetsEmptyAnswer() throws Exception {
    start(MARKETPLACE_CERT);
    server.enqueue(protoResponse(""));
    Marketplace.BuyAssetsRequest order =
        Marketplace.BuyAssetsRequest.parseFrom(fromHex(BUY_REQUEST));
    MarketplaceClient client = client(MARKETPLACE_CERT);
    IOException e =
        assertThrows(
            IOException.class, () -> client.buyAssets(order.getAssetsList(), order.getMaxPrice()));
    assertTrue(e.getMessage().contains("0 asset IDs, expected 1"), e.getMessage());
  }

  /** Two asset IDs for one order cause an IOException. */
  @Test
  void testBuyAssetsTooManyIds() throws Exception {
    start(MARKETPLACE_CERT);
    server.enqueue(protoResponse("0a0a0a08000000000000000f0a0a0a080000000000000010")); // 15, 16
    Marketplace.BuyAssetsRequest order =
        Marketplace.BuyAssetsRequest.parseFrom(fromHex(BUY_REQUEST));
    MarketplaceClient client = client(MARKETPLACE_CERT);
    IOException e =
        assertThrows(
            IOException.class, () -> client.buyAssets(order.getAssetsList(), order.getMaxPrice()));
    assertTrue(e.getMessage().contains("2 asset IDs, expected 1"), e.getMessage());
  }

  /**
   * Does not resend a purchase after the connection drops, because the marketplace may already have
   * bought. The search comes first, because OkHttp resends only over a reused connection.
   */
  @Test
  void testBuyAssetsNotSentTwice() throws Exception {
    start(MARKETPLACE_CERT);
    server.enqueue(protoResponse("")); // the search
    server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST));
    server.enqueue(protoResponse("0a0a0a08000000000000000f10fd4e")); // a second purchase
    Marketplace.BuyAssetsRequest order =
        Marketplace.BuyAssetsRequest.parseFrom(fromHex(BUY_REQUEST));
    MarketplaceClient client = client(MARKETPLACE_CERT);
    client.searchAssets(ScionUtil.parseIA("1-ff00:0:112"), 0, 1, 1000, 1793705366L, 10);

    assertThrows(
        IOException.class, () -> client.buyAssets(order.getAssetsList(), order.getMaxPrice()));
    assertEquals(2, server.getRequestCount(), "the search and one purchase");
  }

  /** Builds the same order as curl on tiny4: 10 s of 1000 kbit/s from asset 17. */
  @Test
  void testOrder() {
    com.google.protobuf.ByteString asset17 =
        com.google.protobuf.ByteString.copyFrom(fromHex("0000000000000011"));
    Marketplace.BuyAsset order = MarketplaceClient.order(asset17, 1000, 1793710861L, 10);
    assertArrayEquals(
        fromHex("0a0800000000000000111206088db6a7d7061a060897b6a7d70620e807"), order.toByteArray());
  }

  /**
   * Redeems asset 15 from testBuyAssets with an answer captured on tiny4, whose key is replaced by
   * 00 to 0f. Also checks the headers that every call sends.
   */
  @Test
  void testRedeemAsset() throws Exception {
    start(MARKETPLACE_CERT);
    server.enqueue(protoResponse("0a10000102030405060708090a0b0c0d0e0f18ec07209402"));

    Marketplace.RedeemAssetResponse reservation = client(MARKETPLACE_CERT).redeemAsset(ASSET_15);
    assertArrayEquals(
        fromHex("000102030405060708090a0b0c0d0e0f"),
        reservation.getAuthenticationKey().toByteArray());
    assertEquals(0, reservation.getReservationId()); // not on the wire: 0 is the default
    assertEquals(276, reservation.getBwDataplaneEncoding()); // 1004 kbit/s, encoded

    RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
    assertEquals("/proto.hummingbird.v1.MarketplaceService/RedeemAsset", request.getPath());
    assertEquals("application/proto", request.getHeader("Content-Type"));
    assertEquals("Bearer test-jwt", request.getHeader("Authorization"));
    assertArrayEquals(
        fromHex("1a08000000000000000f"), request.getBody().readByteArray()); // as curl
  }

  /** The search for the own assets sends the same filters as testSearchAssets, and owned. */
  @Test
  void testOwnedAssets() throws Exception {
    start(MARKETPLACE_CERT);
    server.enqueue(protoResponse(""));
    long ia112 = ScionUtil.parseIA("1-ff00:0:112");

    assertTrue(client(MARKETPLACE_CERT).ownedAssets(ia112, 0, 1, 1000, 1793705366L, 10).isEmpty());

    Marketplace.SearchAssetsRequest sent =
        Marketplace.SearchAssetsRequest.parseFrom(
            server.takeRequest(2, TimeUnit.SECONDS).getBody().readByteArray());
    Marketplace.SearchAssetsRequest notOwned =
        Marketplace.SearchAssetsRequest.parseFrom(fromHex(SEARCH_REQUEST));
    assertTrue(sent.getOwned());
    assertEquals(notOwned, sent.toBuilder().setOwned(false).build());
  }

  /**
   * One call for the whole path, as the Go client makes it: bandwidth and window, no AS. The key is
   * 00 to 0f, as in testRedeemAsset.
   */
  @Test
  void testFetchReservations() throws Exception {
    long ia112 = ScionUtil.parseIA("1-ff00:0:112");
    Marketplace.FetchReservationsResponse answer =
        Marketplace.FetchReservationsResponse.newBuilder()
            .addReservations(
                Marketplace.Reservation.newBuilder()
                    .setReservationId(7)
                    .setIa(ia112)
                    .setIngressId(0)
                    .setEgressId(1)
                    .setBandwidth(1004)
                    .setDataplaneEncoding(276)
                    .setStartsAt(com.google.protobuf.Timestamp.newBuilder().setSeconds(1793705366L))
                    .setStopsAt(com.google.protobuf.Timestamp.newBuilder().setSeconds(1793705376L))
                    .setAuthenticationKey(
                        com.google.protobuf.ByteString.copyFrom(
                            fromHex("000102030405060708090a0b0c0d0e0f"))))
            .build();
    start(MARKETPLACE_CERT);
    server.enqueue(protoResponse(okio.ByteString.of(answer.toByteArray()).hex()));

    List<Marketplace.Reservation> reservations =
        client(MARKETPLACE_CERT).fetchReservations(1000, 1793705366L, 10);
    assertEquals(answer.getReservationsList(), reservations);

    RecordedRequest request = server.takeRequest(2, TimeUnit.SECONDS);
    assertEquals("/proto.hummingbird.v1.MarketplaceService/FetchReservations", request.getPath());
    Marketplace.FetchReservationsRequest sent =
        Marketplace.FetchReservationsRequest.parseFrom(request.getBody().readByteArray());
    assertEquals(1000, sent.getBandwidth());
    assertEquals(1793705366L, sent.getStartsAt().getSeconds());
    assertEquals(1793705376L, sent.getStopsAt().getSeconds());
    assertFalse(sent.hasIa() || sent.hasIngressId() || sent.hasEgressId());
  }

  private static MockResponse protoResponse(String hex) {
    return new MockResponse()
        .addHeader("Content-Type", "application/proto")
        .setBody(new Buffer().write(ByteString.decodeHex(hex)));
  }

  /** Reports the error that the tiny4 marketplace returns for a call without a token. */
  @Test
  void testError() {
    start(MARKETPLACE_CERT);
    server.enqueue(
        new MockResponse()
            .setResponseCode(401)
            .addHeader("Content-Type", "application/json")
            .setBody("{\"code\":\"unauthenticated\",\"message\":\"missing bearer token\"}"));

    IOException e =
        assertThrows(IOException.class, () -> client(MARKETPLACE_CERT).redeemAsset(ASSET_15));
    assertTrue(e.getMessage().contains("unauthenticated"), e.getMessage());
    assertTrue(e.getMessage().contains("missing bearer token"), e.getMessage());
  }

  /** Reports an HTML error page, as a proxy may send instead of a Connect error. */
  @Test
  void testErrorNotConnect() {
    start(MARKETPLACE_CERT);
    server.enqueue(new MockResponse().setResponseCode(502).setBody("<html>Bad Gateway</html>"));
    IOException e =
        assertThrows(IOException.class, () -> client(MARKETPLACE_CERT).redeemAsset(ASSET_15));
    assertTrue(e.getMessage().contains("HTTP 502: <html>Bad Gateway</html>"), e.getMessage());
  }

  /** Page 0 says there is more, so the client asks for page 1, which says there is not. */
  @Test
  void testSearchAssetsPages() throws Exception {
    start(MARKETPLACE_CERT);
    for (boolean hasMore : new boolean[] {true, false}) {
      Marketplace.SearchAssetsResponse page =
          Marketplace.SearchAssetsResponse.newBuilder()
              .addAssets(Marketplace.SearchAsset.getDefaultInstance())
              .setHasMore(hasMore)
              .build();
      server.enqueue(protoResponse(okio.ByteString.of(page.toByteArray()).hex()));
    }
    assertEquals(2, client(MARKETPLACE_CERT).searchAssets(1, 0, 1, 1000, 1793705366L, 10).size());
    for (int page = 0; page < 2; page++) {
      byte[] body = server.takeRequest(2, TimeUnit.SECONDS).getBody().readByteArray();
      assertEquals(page, Marketplace.SearchAssetsRequest.parseFrom(body).getPage());
    }
  }

  /** Reads at most MAX_PAGES pages, although the marketplace says there are more. */
  @Test
  void testSearchAssetsMaxPages() throws Exception {
    start(MARKETPLACE_CERT);
    Marketplace.SearchAssetsResponse page =
        Marketplace.SearchAssetsResponse.newBuilder()
            .addAssets(Marketplace.SearchAsset.getDefaultInstance())
            .setHasMore(true)
            .build();
    // One page more than the client may read, so that a 101st request would not wait forever.
    for (int i = 0; i <= MarketplaceClient.MAX_PAGES; i++) {
      server.enqueue(protoResponse(okio.ByteString.of(page.toByteArray()).hex()));
    }
    List<Marketplace.SearchAsset> assets =
        client(MARKETPLACE_CERT).searchAssets(1, 0, 1, 1000, 1793705366L, 10);
    assertEquals(MarketplaceClient.MAX_PAGES, assets.size());
    assertEquals(MarketplaceClient.MAX_PAGES, server.getRequestCount());
  }

  /** Rejects a server with another certificate, even one for the same name. */
  @Test
  void testRejectsOtherCertificate() {
    start(certificate());
    assertThrows(SSLException.class, () -> client(MARKETPLACE_CERT).redeemAsset(ASSET_15));
  }

  /** Rejects a base URL without http or https already in the constructor. */
  @Test
  void testRejectsUrlWithoutHttp() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new MarketplaceClient("marketplace.local:31888", "test-jwt"));
    assertThrows(
        IllegalArgumentException.class,
        () -> new MarketplaceClient("ftp://marketplace.local:31888", "test-jwt"));
  }

  private void start(HeldCertificate serverCert) {
    HandshakeCertificates handshake =
        new HandshakeCertificates.Builder().heldCertificate(serverCert).build();
    server.useHttps(handshake.sslSocketFactory(), false);
    try {
      server.start();
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Returns a client that trusts only {@code trusted} and resolves marketplace.local locally. */
  private MarketplaceClient client(HeldCertificate trusted) throws IOException {
    return new MarketplaceClient(
        "https://marketplace.local:" + server.getPort(),
        "test-jwt",
        trusted.certificate(),
        InetAddress.getByName(server.getHostName()));
  }

  private static HeldCertificate certificate() {
    return new HeldCertificate.Builder()
        .commonName("marketplace.local")
        .addSubjectAlternativeName("marketplace.local")
        .build();
  }
}
