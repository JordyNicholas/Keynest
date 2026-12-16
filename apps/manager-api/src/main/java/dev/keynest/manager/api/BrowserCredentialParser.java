package dev.keynest.manager.api;

import dev.keynest.manager.auth.SessionTokenDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Unwired transport-edge parsing only. A candidate is not authentication or an authority grant.
 * Future callers must check persisted transport, expiry and owner at the appropriate transaction.
 */
final class BrowserCredentialParser {
  static final String SESSION_COOKIE = "__Host-keynest-session";
  static final String BOOTSTRAP_COOKIE = "__Host-keynest-bootstrap";
  private static final int COOKIE_BUDGET = 8192;
  private static final int AUTHORIZATION_BUDGET = 512;

  enum Channel {
    BEARER, BROWSER_COOKIE, BOOTSTRAP
  }

  record Candidate(Channel channel, String digest) {
    @Override
    public String toString() {
      return "CredentialCandidate[redacted]";
    }
  }

  private BrowserCredentialParser() {
  }

  static Optional<Candidate> parse(List<String> authorizations, List<String> cookieFields) {
    if (authorizations == null || cookieFields == null || authorizations.size() > 1)
      throw invalid();
    Map<String, String> recognized = recognize(cookieFields);
    if (recognized.size() > 1 || (!authorizations.isEmpty() && !recognized.isEmpty()))
      throw invalid();
    if (!authorizations.isEmpty()) {
      String header = authorizations.getFirst();
      if (header == null || header.length() > AUTHORIZATION_BUDGET)
        throw invalid();
      requireHeaderCharacters(header);
      String token = header.trim();
      if (token.regionMatches(true, 0, "Bearer ", 0, 7))
        token = token.substring(7).trim();
      // Preserve AuthService.extractToken's existing bare-token compatibility.
      return Optional.of(candidate(Channel.BEARER, token));
    }
    if (recognized.containsKey(SESSION_COOKIE))
      return Optional.of(candidate(Channel.BROWSER_COOKIE, recognized.get(SESSION_COOKIE)));
    if (recognized.containsKey(BOOTSTRAP_COOKIE))
      return Optional.of(candidate(Channel.BOOTSTRAP, recognized.get(BOOTSTRAP_COOKIE)));
    return Optional.empty();
  }

  /**
   * The bootstrap cookie's own value, only when the request's sole credential is that bootstrap and it is the
   * {@code expected} candidate: the password step of a sign-in with a second factor renews its Max-Age (ADR-0029 §3).
   */
  static Optional<char[]> bootstrapValue(List<String> cookieFields, Candidate expected) {
    if (cookieFields == null || expected == null || expected.channel() != Channel.BOOTSTRAP)
      return Optional.empty();
    var parsed = parse(List.of(), cookieFields);
    if (parsed.isEmpty() || !parsed.orElseThrow().equals(expected))
      return Optional.empty();
    return Optional.of(recognize(cookieFields).get(BOOTSTRAP_COOKIE).toCharArray());
  }

  private static Map<String, String> recognize(List<String> cookieFields) {
    Map<String, String> recognized = new HashMap<>();
    int cookieCharacters = 0;
    boolean first = true;
    for (String field : cookieFields) {
      int separator = first ? 0 : 2; // Account for coalesced Cookie fields separated by "; ".
      first = false;
      if (field == null || field.length() > COOKIE_BUDGET - cookieCharacters - separator)
        throw invalid();
      cookieCharacters += field.length() + separator;
      requireHeaderCharacters(field);
      for (String fragment : field.split(";", -1)) {
        String pair = fragment.stripLeading();
        int equals = pair.indexOf('=');
        String namePart = equals < 0 ? pair : pair.substring(0, equals);
        String name = namePart.stripTrailing();
        if (!SESSION_COOKIE.equals(name) && !BOOTSTRAP_COOKIE.equals(name))
          continue;
        if (equals < 0 || !name.equals(namePart) || recognized.containsKey(name))
          throw invalid();
        recognized.put(name, pair.substring(equals + 1));
      }
    }
    return recognized;
  }

  private static Candidate candidate(Channel channel, String value) {
    if (value.length() != 43)
      throw invalid();
    byte[] decoded;
    try {
      decoded = Base64.getUrlDecoder().decode(value);
    } catch (IllegalArgumentException malformed) {
      throw invalid();
    }
    try {
      if (decoded.length != 32 || !Base64.getUrlEncoder().withoutPadding().encodeToString(decoded).equals(value))
        throw invalid();
    } finally {
      Arrays.fill(decoded, (byte) 0);
    }
    return new Candidate(channel, SessionTokenDigest.digest(value));
  }

  private static void requireHeaderCharacters(String header) {
    for (int i = 0; i < header.length(); i++) {
      char c = header.charAt(i);
      if ((c < 32 && c != '\t') || c > 126)
        throw invalid();
    }
  }

  private static IllegalArgumentException invalid() {
    // No input, raw credential, digest or decoder exception is included.
    return new IllegalArgumentException("invalid session credentials");
  }
}
