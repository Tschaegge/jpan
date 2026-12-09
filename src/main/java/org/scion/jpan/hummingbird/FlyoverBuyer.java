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
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import org.scion.jpan.Path;
import org.scion.jpan.PathMetadata;
import org.scion.jpan.internal.header.HummingbirdPathRaw;
import org.scion.jpan.proto.hummingbird.Marketplace;

/**
 * Buys flyovers for SCION paths from a Hummingbird marketplace. For every AS on a path, it buys a
 * slice of the cheapest fitting asset and redeems it for a flyover, if there are any fitting assets
 * for that AS.
 */
public final class FlyoverBuyer {

  private final MarketplaceClient marketplace;
  private final long maxPrice;

  /** Creates a buyer that spends at most maxPrice per {@link #buyPath} call. */
  public FlyoverBuyer(MarketplaceClient marketplace, long maxPrice) {
    this.marketplace = marketplace;
    this.maxPrice = maxPrice;
  }

  /**
   * Buys and redeems one flyover for every AS with a fitting asset on a SCION path. The chosen
   * assets are bought together: all or none.
   *
   * @param bandwidth in kbit/s
   * @param startTime in Unix seconds. It must be in the past, or the routers drop the packets.
   * @param duration in seconds. It is rounded up to the time steps of the asset.
   * @return one flyover per hop field, for {@link HummingbirdRequestPath}. Hop fields without a
   *     flyover have null.
   * @throws IOException if the total price exceeds maxPrice or a call to the marketplace fails. In
   *     the last case, the flyovers may be paid.
   */
  public Flyover[] buyPath(Path scionPath, int bandwidth, long startTime, int duration)
      throws IOException {
    if (scionPath.getRawPath().length == 0) {
      return new Flyover[0]; // The destination is in the local AS, so there is nothing to buy.
    }
    // Convert as HummingbirdRequestPath does, so that the flyover slots match.
    byte[] rawPath = HummingbirdRequestPath.toHummingbird(scionPath);
    HummingbirdPathRaw path = HummingbirdPathRaw.create(ByteBuffer.wrap(rawPath));
    Flyover[] flyovers = new Flyover[path.getHopFieldCount()];
    // Hop fields do not contain the ISD-AS, so it is taken from the metadata.
    List<PathMetadata.PathInterface> interfaces = scionPath.getMetadata().getInterfaces();

    // At a segment change an AS has two hop fields. Only the first one gets a flyover.
    List<Integer> slots = new ArrayList<>();
    for (int i = 0; i < flyovers.length; i++) {
      if (path.getCrossOver(i) != 1) {
        slots.add(i);
      }
    }

    List<Marketplace.BuyAsset> orders = new ArrayList<>();
    List<Integer> orderSlots = new ArrayList<>(); // The slot of orders.get(n).
    for (int n = 0; n < slots.size(); n++) {
      int slot = slots.get(n);
      // The metadata lists two interfaces per link, so AS n first appears at index 2n - 1.
      long isdAs = interfaces.get(n == 0 ? 0 : 2 * n - 1).getIsdAs();
      Marketplace.BuyAsset order =
          chooseOrder(
              isdAs,
              path.getFlyoverIngress(slot),
              path.getFlyoverEgress(slot),
              bandwidth,
              startTime,
              duration);
      if (order != null) { // An AS without a fitting asset gets no flyover.
        orders.add(order);
        orderSlots.add(slot);
      }
    }
    if (orders.isEmpty()) {
      return flyovers; // No AS sells a fitting asset, so nothing is bought.
    }

    Marketplace.BuyAssetsResponse bought = marketplace.buyAssets(orders, maxPrice);
    // Each asset is redeemed with its own call. The response lists the assets in request order.
    for (int n = 0; n < orders.size(); n++) {
      int slot = orderSlots.get(n);
      flyovers[slot] =
          redeem(
              bought.getAssets(n).getAssetId(),
              path.getFlyoverIngress(slot),
              path.getFlyoverEgress(slot),
              orders.get(n));
    }
    return flyovers;
  }

  /**
   * Redeems a bought asset and returns its flyover.
   *
   * @param assetId the ID returned by {@link MarketplaceClient#buyAssets}, not the ID of the search
   * @throws IOException if the call fails
   */
  private Flyover redeem(ByteString assetId, int ingress, int egress, Marketplace.BuyAsset order)
      throws IOException {
    Marketplace.RedeemAssetResponse reservation = marketplace.redeemAsset(assetId);
    long start = order.getStartsAtExactly().getSeconds();
    long duration = order.getStopsAtExactly().getSeconds() - start;
    return new Flyover(
        ingress,
        egress,
        reservation.getReservationId(),
        reservation.getBwDataplaneEncoding(),
        start,
        (int) duration,
        reservation.getAuthenticationKey().toByteArray());
  }

  /**
   * Searches the assets of one interface pair and builds an order for the cheapest one that fits.
   * The order rounds the duration and the bandwidth up to what the asset requires.
   *
   * @return null if no asset fits
   * @throws IOException if the search fails
   */
  private Marketplace.BuyAsset chooseOrder(
      long isdAs, int ingress, int egress, int bandwidth, long startTime, int duration)
      throws IOException {
    List<Marketplace.SearchAsset> assets =
        marketplace.searchAssets(isdAs, ingress, egress, bandwidth, startTime, duration);
    Marketplace.SearchAsset cheapest = null;
    long cheapestPrice = Long.MAX_VALUE;
    long cheapestDuration = 0;
    long cheapestBandwidth = 0;
    for (Marketplace.SearchAsset asset : assets) {
      long billable = billableDuration(asset, duration);
      long billableBandwidth = Math.max(bandwidth, Integer.toUnsignedLong(asset.getBandwidthMin()));
      boolean fits =
          billable > 0
              && billable <= 0xFFFF // ResDuration has 16 bits in the flyover hop field
              && asset.getStopsAt().getSeconds() >= startTime + billable
              && Integer.toUnsignedLong(asset.getBandwidth()) >= billableBandwidth
              // The marketplace sells slices above these maxima, but refuses to redeem them.
              && billable <= Integer.toUnsignedLong(asset.getTimeMaxDuration())
              && billableBandwidth <= Integer.toUnsignedLong(asset.getBandwidthMax());
      long price = price(asset, billableBandwidth, billable);
      if (fits && price < cheapestPrice) { // on a tie, the lower asset ID wins
        cheapest = asset;
        cheapestPrice = price;
        cheapestDuration = billable;
        cheapestBandwidth = billableBandwidth;
      }
    }
    if (cheapest == null) {
      return null;
    }
    return MarketplaceClient.order(
        cheapest.getAssetId(), (int) cheapestBandwidth, startTime, (int) cheapestDuration);
  }

  /**
   * Returns the duration in seconds that an asset sells for a requested duration: at least the
   * asset's minimum duration, rounded up to its granularity.
   *
   * @return 0 if the asset has no granularity and cannot be bought
   */
  static long billableDuration(Marketplace.SearchAsset asset, int duration) {
    long granularity = Integer.toUnsignedLong(asset.getTimeGranularity());
    if (granularity == 0) {
      return 0;
    }
    long atLeast = Math.max(duration, Integer.toUnsignedLong(asset.getTimeMinDuration()));
    return (atLeast + granularity - 1) / granularity * granularity;
  }

  /**
   * Returns the price of an order without the marketplace's transaction fee: unit price times
   * bandwidth times duration.
   *
   * @return {@link Long#MAX_VALUE} if the result overflows
   */
  static long price(Marketplace.SearchAsset asset, long bandwidth, long billableDuration) {
    long unitPrice = Integer.toUnsignedLong(asset.getPrice());
    // a * b * c > Long.MAX_VALUE exactly when c > Long.MAX_VALUE / a / b, which cannot overflow.
    if (unitPrice != 0
        && bandwidth != 0
        && billableDuration > Long.MAX_VALUE / unitPrice / bandwidth) {
      return Long.MAX_VALUE;
    }
    return unitPrice * bandwidth * billableDuration;
  }
}
