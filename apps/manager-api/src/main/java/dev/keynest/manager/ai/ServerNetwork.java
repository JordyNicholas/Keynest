package dev.keynest.manager.ai;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.util.List;

/**
 * ADR-0042 §4: which addresses an operator's own server may have. A private server is on this machine or on a private
 * network; a public one has a global unicast address. Link-local, multicast, broadcast, unspecified and reserved
 * addresses, the IPv6 ranges that carry an IPv4 address, and the addresses where clouds hand out a machine's own
 * credentials are never allowed. Java turns an IPv4-mapped IPv6 address into its IPv4 form, which is what is judged.
 */
enum ServerNetwork {
  PRIVATE, PUBLIC;

  /** A range as its first address and the number of leading bits that count. */
  private record Range(byte[] first, int bits) {
    static Range of(String cidr) {
      int slash = cidr.indexOf('/');
      return new Range(literal(cidr.substring(0, slash)).getAddress(), Integer.parseInt(cidr.substring(slash + 1)));
    }

    boolean holds(byte[] address) {
      if (address.length != first.length)
        return false;
      for (int bit = 0; bit < bits; bit++) {
        int mask = 0x80 >> (bit % 8);
        if ((address[bit / 8] & mask) != (first[bit / 8] & mask))
          return false;
      }
      return true;
    }
  }

  private static List<Range> ranges(String... cidrs) {
    return java.util.Arrays.stream(cidrs).map(Range::of).toList();
  }

  private static final List<Range> LOOPBACK = ranges("127.0.0.0/8", "::1/128");

  private static final List<Range> ON_PRIVATE_NETWORKS = ranges("127.0.0.0/8", "::1/128", "10.0.0.0/8", "172.16.0.0/12",
    "192.168.0.0/16", "100.64.0.0/10", "fc00::/7");

  /**
   * Cloud metadata and platform addresses inside the ranges above or that look public, read from each cloud's pages on
   * December 31, 2026: Alibaba, Azure, AWS and its Kubernetes agent, Google, Oracle, Scaleway and Akamai. Most clouds
   * use a link-local address, which is refused anyway.
   */
  private static final List<Range> CLOUD_PLATFORMS = ranges("100.100.100.200/32", "168.63.129.16/32", "fd00:ec2::/32",
    "fd20:ce::/32", "fd00:c1::a9fe:a9fe/128", "fd00:42::42/128", "fd00:a9fe:a9fe::1/128", "fd00:100::100:200/128");

  /** IPv4 ranges that IANA sets aside, so nothing in them is an ordinary public server. */
  private static final List<Range> NOT_PUBLIC_IPV4 = ranges("0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8",
    "169.254.0.0/16", "172.16.0.0/12", "192.0.0.0/24", "192.0.2.0/24", "192.31.196.0/24", "192.52.193.0/24",
    "192.88.99.0/24", "192.168.0.0/16", "192.175.48.0/24", "198.18.0.0/15", "198.51.100.0/24", "203.0.113.0/24",
    "224.0.0.0/4", "240.0.0.0/4");

  private static final List<Range> GLOBAL_IPV6 = ranges("2000::/3");

  /** Inside {@code 2000::/3}: protocol assignments with Teredo, documentation and 6to4. NAT64 is outside it. */
  private static final List<Range> NOT_PUBLIC_IPV6 = ranges("2001::/23", "2001:db8::/32", "2002::/16",
    "2620:4f:8000::/48", "3fff::/20");

  boolean allows(InetAddress address) {
    byte[] bytes = address.getAddress();
    if (in(CLOUD_PLATFORMS, bytes))
      return false;
    if (this == PRIVATE)
      return in(ON_PRIVATE_NETWORKS, bytes);
    return address instanceof Inet4Address
      ? !in(NOT_PUBLIC_IPV4, bytes)
      : in(GLOBAL_IPV6, bytes) && !in(NOT_PUBLIC_IPV6, bytes);
  }

  /** Whether the address is this machine itself. */
  static boolean loopback(InetAddress address) {
    return in(LOOPBACK, address.getAddress());
  }

  private static boolean in(List<Range> ranges, byte[] address) {
    return ranges.stream().anyMatch(range -> range.holds(address));
  }

  /** An address already written as numbers; never a name, so nothing is looked up. */
  static InetAddress literal(String numbers) {
    try {
      return InetAddress.getByName(numbers);
    } catch (java.net.UnknownHostException impossible) {
      throw new IllegalArgumentException("not an address");
    }
  }
}
