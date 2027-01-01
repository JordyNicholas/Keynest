package dev.keynest.manager.ai;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** ADR-0042 §4: which addresses an operator's own server may have. */
class ServerNetworkTest {
  private static InetAddress address(String numbers) {
    return ServerNetwork.literal(numbers);
  }

  @ParameterizedTest
  @ValueSource(strings = {"127.0.0.1", "127.255.255.254", "::1", "10.0.0.1", "10.255.255.255", "172.16.0.1",
    "172.31.255.255", "192.168.0.1", "192.168.255.1", "100.64.0.1", "100.127.255.1", "fc00::1", "fd12:3456:789a::1"})
  void privateServersAreOnThisMachineOrAPrivateNetwork(String numbers) {
    assertThat(ServerNetwork.PRIVATE.allows(address(numbers))).isTrue();
    assertThat(ServerNetwork.PUBLIC.allows(address(numbers))).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {"8.8.8.8", "172.15.255.255", "172.32.0.1", "100.63.255.255", "100.128.0.1", "192.169.0.1",
    "11.0.0.1", "2606:4700::1111", "2a00:1450::1"})
  void publicServersHaveAGlobalAddress(String numbers) {
    assertThat(ServerNetwork.PUBLIC.allows(address(numbers))).isTrue();
    assertThat(ServerNetwork.PRIVATE.allows(address(numbers))).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {
    // Link-local with the usual cloud metadata addresses, unspecified, multicast, broadcast and reserved.
    "169.254.169.254", "169.254.170.2", "169.254.0.23", "fe80::a9fe:a9fe", "fe80::1", "0.0.0.0", "0.1.2.3", "::",
    "224.0.0.1", "239.255.255.255", "ff02::1", "255.255.255.255", "240.0.0.1", "192.0.0.192", "192.0.2.1", "198.18.0.1",
    "198.51.100.1", "203.0.113.1", "2001:db8::1", "3fff::1", "2620:4f:8000::1",
    // Cloud platforms inside the private ranges, or that look public.
    "100.100.100.200", "168.63.129.16", "fd00:ec2::254", "fd00:ec2::23", "fd20:ce::254", "fd00:c1::a9fe:a9fe",
    "fd00:42::42", "fd00:a9fe:a9fe::1", "fd00:100::100:200",
    // IPv6 that carries an IPv4 address: NAT64, 6to4, Teredo and the old compatible form.
    "64:ff9b::a00:1", "64:ff9b:1::a00:1", "2002:a00:1::1", "2001::1", "::a00:1", "fec0::1"})
  void neverAllowsTheRest(String numbers) {
    assertThat(ServerNetwork.PRIVATE.allows(address(numbers))).isFalse();
    assertThat(ServerNetwork.PUBLIC.allows(address(numbers))).isFalse();
  }

  @Test
  void judgesAMappedAddressAsTheIpv4AddressItIs() {
    assertThat(ServerNetwork.PRIVATE.allows(address("::ffff:10.0.0.1"))).isTrue();
    assertThat(ServerNetwork.PRIVATE.allows(address("::ffff:169.254.169.254"))).isFalse();
    assertThat(ServerNetwork.PUBLIC.allows(address("::ffff:127.0.0.1"))).isFalse();
  }

  @Test
  void knowsThisMachine() {
    assertThat(ServerNetwork.loopback(address("127.0.0.1"))).isTrue();
    assertThat(ServerNetwork.loopback(address("::1"))).isTrue();
    assertThat(ServerNetwork.loopback(address("10.0.0.1"))).isFalse();
  }
}
