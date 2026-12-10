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

import com.google.protobuf.ByteString;
import com.google.protobuf.Timestamp;
import java.io.IOException;
import java.net.InetAddress;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;
import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.scion.jpan.proto.hummingbird.Marketplace;
import org.scion.jpan.proto.hummingbird.MarketplaceServiceGrpc;

/**
 * A MarketplaceClient calls a Hummingbird marketplace with the Connect protocol, which sends
 * protobuf messages with HTTP POST. Applications create a client and pass it to {@link
 * FlyoverBuyer}.
 *
 * <p>Calls use OkHttp's default timeouts of 10 s for connecting, writing and reading.
 */
public final class MarketplaceClient {

  /** Maximum number of result pages read per search. */
  static final int MAX_PAGES = 100;

  private static final String SERVICE_PATH = "/" + MarketplaceServiceGrpc.SERVICE_NAME + "/";

  private final OkHttpClient httpClient;
  private final String baseUrl;
  private final String jwt;

  /**
   * Creates a client for a marketplace whose certificate is signed by a CA that the JVM trusts.
   *
   * @param baseUrl the URL of the marketplace, for example https://marketplace.example.org:31888
   * @param jwt the token of the marketplace account. It is sent in cleartext if {@code baseUrl}
   *     uses http.
   * @throws IllegalArgumentException if {@code baseUrl} is not an http or https URL
   */
  public MarketplaceClient(String baseUrl, String jwt) {
    this(baseUrl, jwt, new OkHttpClient());
  }

  /**
   * Creates a client for a marketplace with a self-signed certificate.
   *
   * @param baseUrl the URL of the marketplace, for example https://marketplace.local:31888
   * @param jwt the token of the marketplace account. It is sent in cleartext if {@code baseUrl}
   *     uses http.
   * @param certificate the only certificate that the client trusts
   * @param address the IP address of the host in {@code baseUrl}, for example 127.0.0.1
   * @throws IllegalArgumentException if {@code baseUrl} is not an http or https URL, or if the
   *     certificate cannot be used
   */
  public MarketplaceClient(
      String baseUrl, String jwt, X509Certificate certificate, InetAddress address) {
    this(baseUrl, jwt, pinnedClient(HttpUrl.get(baseUrl).host(), certificate, address));
  }

  private MarketplaceClient(String baseUrl, String jwt, OkHttpClient httpClient) {
    HttpUrl.get(baseUrl); // throws unless baseUrl is an http or https URL
    this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
    this.jwt = jwt;
    // Never resend a call: a purchase may already have gone through.
    this.httpClient = httpClient.newBuilder().retryOnConnectionFailure(false).build();
  }

  /**
   * Returns the assets on sale that support the bandwidth and the time window for the interface
   * pair.
   *
   * @param ingress in travel direction, 0 if the path starts in this AS
   * @param egress in travel direction, 0 if the path ends in this AS
   * @param bandwidth in kbit/s
   * @param startTime in Unix seconds
   * @param duration in seconds
   * @throws IOException if a call fails
   */
  List<Marketplace.SearchAsset> searchAssets(
      long isdAs, int ingress, int egress, int bandwidth, long startTime, int duration)
      throws IOException {
    return search(
        Marketplace.SearchAssetsRequest.newBuilder()
            .setIa(isdAs)
            .setIfIdIngress(ingress)
            .setIfIdEgress(egress)
            .setMinRequiredBw(bandwidth)
            .setStartsAtLatest(Timestamp.newBuilder().setSeconds(startTime).build())
            .setStopsAtEarliest(Timestamp.newBuilder().setSeconds(startTime + duration).build()));
  }

  /**
   * Returns this account's unredeemed assets in all ASes that cover the whole time window. A retry
   * finds a purchase whose answer got lost here, so that it does not buy again.
   *
   * @param bandwidth in kbit/s, only returns assets with at least this bandwidth
   * @param startTime in Unix seconds
   * @param duration in seconds
   * @throws IOException if a call fails
   */
  List<Marketplace.SearchAsset> searchOwnedAssets(int bandwidth, long startTime, int duration)
      throws IOException {
    return search(
        Marketplace.SearchAssetsRequest.newBuilder()
            .setOwned(true)
            .setMinRequiredBw(bandwidth)
            .setStartsAtLatest(Timestamp.newBuilder().setSeconds(startTime).build())
            .setStopsAtEarliest(Timestamp.newBuilder().setSeconds(startTime + duration).build()));
  }

  /** Sends a search and reads every page of the answer, at most MAX_PAGES. */
  private List<Marketplace.SearchAsset> search(Marketplace.SearchAssetsRequest.Builder request)
      throws IOException {
    List<Marketplace.SearchAsset> assets = new ArrayList<>();
    for (int page = 0; page < MAX_PAGES; page++) {
      byte[] body = request.setPage(page).build().toByteArray();
      Marketplace.SearchAssetsResponse response =
          Marketplace.SearchAssetsResponse.parseFrom(post("SearchAssets", body));
      assets.addAll(response.getAssetsList());
      if (!response.getHasMore()) {
        return assets;
      }
    }
    return assets;
  }

  /**
   * Builds an order for one asset slice.
   *
   * @param assetId as returned by {@link #searchAssets}
   * @param bandwidth in kbit/s
   * @param startTime in Unix seconds
   * @param duration in seconds
   */
  static Marketplace.BuyAsset order(
      ByteString assetId, int bandwidth, long startTime, int duration) {
    return Marketplace.BuyAsset.newBuilder()
        .setAssetId(assetId)
        .setStartsAtExactly(Timestamp.newBuilder().setSeconds(startTime).build())
        .setStopsAtExactly(Timestamp.newBuilder().setSeconds(startTime + duration).build())
        .setBandwidthExact(bandwidth)
        .build();
  }

  /**
   * Buys several asset slices in one purchase. If one slice cannot be bought or the total price
   * exceeds maxPrice, nothing is bought. Each bought slice becomes a new asset with a new ID.
   *
   * @param assets built with {@link #order}
   * @return the IDs of the bought assets in the order of {@code assets}, and the total price
   *     including fees
   * @throws IOException if nothing was bought, or if the answer was lost or malformed. In the
   *     second case, the purchase may have gone through.
   */
  Marketplace.BuyAssetsResponse buyAssets(List<Marketplace.BuyAsset> assets, long maxPrice)
      throws IOException {
    byte[] request =
        Marketplace.BuyAssetsRequest.newBuilder()
            .addAllAssets(assets)
            .setMaxPrice(maxPrice)
            .build()
            .toByteArray();
    Marketplace.BuyAssetsResponse response =
        Marketplace.BuyAssetsResponse.parseFrom(post("BuyAssets", request));
    // Without exactly one ID per order, the IDs cannot be matched to the orders.
    if (response.getAssetsCount() != assets.size()) {
      throw new IOException(
          "Marketplace answered BuyAssets with "
              + response.getAssetsCount()
              + " asset IDs, expected "
              + assets.size());
    }
    return response;
  }

  /**
   * Redeems a bought asset for a reservation.
   *
   * @param assetId as returned by {@link #buyAssets}
   * @return the reservation ID, the encoded bandwidth and the authentication key
   */
  Marketplace.RedeemAssetResponse redeemAsset(ByteString assetId) throws IOException {
    byte[] request =
        Marketplace.RedeemAssetRequest.newBuilder().setIfPairAssetId(assetId).build().toByteArray();
    return Marketplace.RedeemAssetResponse.parseFrom(post("RedeemAsset", request));
  }

  /**
   * Returns this account's reservations in all ASes that cover the whole time window. A retry finds
   * a redemption whose answer got lost here, so that it does not buy again.
   *
   * @param bandwidth in kbit/s, only returns reservations with at least this bandwidth
   * @param startTime absolute Unix seconds
   * @param duration length of the time window in seconds
   */
  List<Marketplace.Reservation> fetchReservations(int bandwidth, long startTime, int duration)
      throws IOException {
    byte[] request =
        Marketplace.FetchReservationsRequest.newBuilder()
            .setBandwidth(bandwidth)
            .setStartsAt(Timestamp.newBuilder().setSeconds(startTime).build())
            .setStopsAt(Timestamp.newBuilder().setSeconds(startTime + duration).build())
            .build()
            .toByteArray();
    return Marketplace.FetchReservationsResponse.parseFrom(post("FetchReservations", request))
        .getReservationsList();
  }

  /**
   * Calls one method of the marketplace.
   *
   * @param method the name of the rpc in marketplace.proto
   * @throws IOException if the marketplace cannot be reached or answers with an error
   */
  private byte[] post(String method, byte[] request) throws IOException {
    Request httpRequest =
        new Request.Builder()
            .url(this.baseUrl + SERVICE_PATH + method)
            .addHeader("Content-Type", "application/proto")
            .addHeader("Authorization", "Bearer " + jwt)
            .post(RequestBody.create(request))
            .build();
    try (Response response = httpClient.newCall(httpRequest).execute()) {
      if (response.isSuccessful()) {
        return response.body().bytes();
      }
      // Connect errors are JSON, but a proxy may answer with HTML.
      String body = response.body().string();
      String start = body.length() > 200 ? body.substring(0, 200) + "..." : body;
      throw new IOException(
          "Marketplace call " + method + " failed: HTTP " + response.code() + ": " + start);
    }
  }

  private static OkHttpClient pinnedClient(
      String host, X509Certificate certificate, InetAddress address) {
    try {
      // Trust only this certificate, not the CAs of the JVM.
      KeyStore trusted = KeyStore.getInstance(KeyStore.getDefaultType());
      trusted.load(null, null);
      trusted.setCertificateEntry("marketplace", certificate);
      TrustManagerFactory factory =
          TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      factory.init(trusted);
      X509TrustManager trustManager = (X509TrustManager) factory.getTrustManagers()[0];
      SSLContext tls = SSLContext.getInstance("TLS");
      tls.init(null, new TrustManager[] {trustManager}, null);

      // Resolve the host of baseUrl to address, like curl --resolve. Other names use DNS.
      Dns resolve =
          name -> name.equals(host) ? Collections.singletonList(address) : Dns.SYSTEM.lookup(name);
      return new OkHttpClient.Builder()
          .sslSocketFactory(tls.getSocketFactory(), trustManager)
          .dns(resolve)
          .build();
    } catch (GeneralSecurityException | IOException e) {
      throw new IllegalArgumentException("Cannot trust the marketplace certificate", e);
    }
  }
}
