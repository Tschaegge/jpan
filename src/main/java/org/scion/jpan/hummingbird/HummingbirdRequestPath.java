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

import java.net.InetAddress;
import java.nio.ByteBuffer;
import org.scion.jpan.Path;
import org.scion.jpan.PathMetadata;
import org.scion.jpan.RequestPath;
import org.scion.jpan.internal.header.HeaderConstants;
import org.scion.jpan.internal.header.HummingbirdPathConverter;

/**
 * A request path with Hummingbird flyovers. {@link #getRawPath()} returns the Hummingbird bytes.
 * {@link #getMetadata()} returns the metadata of the original SCION path, so its {@link
 * PathMetadata#getRawPath()} returns the SCION bytes.
 */
public class HummingbirdRequestPath extends RequestPath {

  private final FlyoverAuthenticator authenticator;
  // Runs once the first packet is written, so that a selector learns that the application sends;
  // null for a path that the application built itself.
  private final Runnable onFirstPacket;
  private volatile boolean written;

  /**
   * Turns a SCION path into a Hummingbird path that sends with the given reservations. Writing a
   * packet throws an IllegalArgumentException while a flyover has not started by the local clock or
   * started more than 65535 s ago (Appendix A.4).
   *
   * @param scionPath a {@link RequestPath} from JPAN's path lookup
   * @param flyovers one slot per hop field, slot 0 is the local AS. null where there is no
   *     reservation, and an empty array for none at all
   * @throws IllegalArgumentException if {@code scionPath} is not a SCION {@link RequestPath}, is
   *     empty, or the flyovers do not match it
   */
  public HummingbirdRequestPath(Path scionPath, Flyover[] flyovers) {
    this(scionPath, flyovers, null);
  }

  /**
   * Like {@link #HummingbirdRequestPath(Path, Flyover[])}, and runs onFirstPacket when the first
   * packet is written with this path, and with each copy of it.
   */
  HummingbirdRequestPath(Path scionPath, Flyover[] flyovers, Runnable onFirstPacket) {
    super(
        scionPath.getMetadata(),
        toHummingbird(scionPath, flyovers),
        scionPath.getFirstHopAddress(),
        scionPath.getLocalIsdAs(),
        scionPath.getRemoteIsdAs(),
        scionPath.getRemoteAddress(),
        scionPath.getRemotePort());
    this.authenticator = new FlyoverAuthenticator(getRawPath(), flyovers);
    this.onFirstPacket = onFirstPacket;
  }

  /** The same path as {@code original}, to dstIP and dstPort. */
  private HummingbirdRequestPath(HummingbirdRequestPath original, InetAddress dstIP, int dstPort) {
    super(
        original.getMetadata(),
        original.getRawPath(),
        original.getFirstHopAddress(),
        original.getLocalIsdAs(),
        original.getRemoteIsdAs(),
        dstIP,
        dstPort);
    // Shared, so the counter of the two paths keeps counting up together.
    this.authenticator = original.authenticator;
    this.onFirstPacket = original.onFirstPacket;
  }

  private static byte[] toHummingbird(Path scionPath, Flyover[] flyovers) {
    byte[] path = toHummingbird(scionPath);
    FlyoverAuthenticator.checkFlyovers(path, flyovers);
    return FlyoverAuthenticator.insertFlyovers(path, flyovers);
  }

  /**
   * Converts a SCION path to the bytes of a Hummingbird path without flyovers.
   *
   * @throws IllegalArgumentException if {@code scionPath} is not a SCION {@link RequestPath} or is
   *     empty
   */
  static byte[] toHummingbird(Path scionPath) {
    // A HummingbirdRequestPath is also a RequestPath, but it is already converted.
    if (!(scionPath instanceof RequestPath) || scionPath instanceof HummingbirdRequestPath) {
      throw new IllegalArgumentException("The path must be a SCION request path.");
    }
    if (scionPath.getRawPath().length == 0) {
      throw new IllegalArgumentException("Length of Path can't be 0");
    }
    return HummingbirdPathConverter.convertFromScion(scionPath.getRawPath(), 0, 0, 0);
  }

  @Override
  public Path copy(InetAddress dstIP, int dstPort) {
    // The flyover MACs cover the destination AS only, so they hold for any host in it.
    return new HummingbirdRequestPath(this, dstIP, dstPort);
  }

  @Override
  public int getPathType() {
    return HeaderConstants.PathTypes.HUMMINGBIRD.code();
  }

  @Override
  public void writePath(ByteBuffer buffer, int packetLength) {
    int start = buffer.position();
    super.writePath(buffer, packetLength);
    authenticator.authenticate(buffer, start, getRemoteIsdAs(), packetLength);
    if (!written) {
      written = true;
      if (onFirstPacket != null) {
        onFirstPacket.run();
      }
    }
  }
}
