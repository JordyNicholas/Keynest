package dev.keynest.manager.agent;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * An address an agent is sent back to after approval (ADR-0044 §3): {@code https} on a host name, or {@code http} on
 * this computer. A request must name a listed address exactly; for this computer only the port may differ (RFC 9700).
 */
record ReturnAddress(String text, String host, boolean local) {
  static final int MAX_LENGTH = 512;
  private static final Pattern PLAIN = Pattern.compile("[A-Za-z0-9\\-._~:/?\\[\\]@!$&'()*+,;=%]{1,512}");
  private static final Pattern NAME = Pattern
    .compile("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)+");
  private static final Pattern DIGITS = Pattern.compile("[0-9]+");

  /** Empty unless the text is an address that may be listed. */
  static Optional<ReturnAddress> parse(String text) {
    if (text == null || !PLAIN.matcher(text).matches())
      return Optional.empty();
    URI uri;
    try {
      uri = new URI(text).parseServerAuthority();
    } catch (URISyntaxException invalid) {
      return Optional.empty();
    }
    String host = uri.getHost();
    if (host == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null || uri.getRawPath() == null
      || !uri.getRawPath().startsWith("/") || uri.getPort() == 0 || uri.getPort() > 65_535
      || uri.getRawAuthority().endsWith(":"))
      return Optional.empty();
    if ("http".equals(uri.getScheme())
      && (host.equals("localhost") || host.equals("127.0.0.1") || host.equals("[::1]")))
      return Optional.of(new ReturnAddress(text, host, true));
    if (!"https".equals(uri.getScheme()) || !NAME.matcher(host).matches()
      || DIGITS.matcher(host.substring(host.lastIndexOf('.') + 1)).matches())
      return Optional.empty();
    return Optional.of(new ReturnAddress(text, host, false));
  }

  /** Whether {@code requested} is this listed address, letting only the port differ on this computer. */
  boolean accepts(String requested) {
    if (text.equals(requested))
      return true;
    if (!local)
      return false;
    return parse(requested).filter(ReturnAddress::local)
      .filter(other -> other.host.equals(host) && withoutPort(other.text).equals(withoutPort(text))).isPresent();
  }

  /** This address with parameters added to whatever query it already has. */
  String with(String encodedParameters) {
    return text + (text.indexOf('?') < 0 ? "?" : text.endsWith("?") || text.endsWith("&") ? "" : "&")
      + encodedParameters;
  }

  private static String withoutPort(String address) {
    int start = address.indexOf("://") + 3;
    int path = address.indexOf('/', start);
    String authority = address.substring(start, path);
    int colon = authority.indexOf(':', authority.indexOf(']') + 1);
    return address.substring(0, start) + (colon < 0 ? authority : authority.substring(0, colon))
      + address.substring(path);
  }
}
