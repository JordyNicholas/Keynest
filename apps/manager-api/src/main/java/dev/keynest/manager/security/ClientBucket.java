package dev.keynest.manager.security;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;

/** Groups resolved client addresses for per-client limits; IPv6 by /64 (#395). */
public final class ClientBucket {
  /** Bucket for callers without a resolved client; matches ClientIpResolver's fallback. */
  public static final String UNKNOWN = "unknown-peer";

  private ClientBucket() {
  }

  public static String of(String resolvedClient) {
    if (resolvedClient == null || resolvedClient.isBlank() || UNKNOWN.equals(resolvedClient))
      return UNKNOWN;
    if (resolvedClient.indexOf(':') < 0)
      return resolvedClient;
    // The JDK parses a literal only when the first character is a hex digit or ':'; anything else would be resolved
    // by name. Requiring that first character and hex/':'/'.' afterwards keeps getByName literal-only. 45 characters
    // is the longest IPv6 text form.
    if (resolvedClient.length() > 45 || !resolvedClient.matches("[0-9A-Fa-f:][0-9A-Fa-f:.]*"))
      return UNKNOWN;
    try {
      InetAddress address = InetAddress.getByName(resolvedClient);
      if (!(address instanceof Inet6Address))
        return address.getHostAddress();
      byte[] bytes = address.getAddress();
      Arrays.fill(bytes, 8, 16, (byte) 0);
      return InetAddress.getByAddress(bytes).getHostAddress() + "/64";
    } catch (UnknownHostException | SecurityException invalid) {
      return UNKNOWN;
    }
  }
}
