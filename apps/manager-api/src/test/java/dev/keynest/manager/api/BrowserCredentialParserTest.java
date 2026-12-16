package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.keynest.manager.auth.SessionTokenDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.Test;

class BrowserCredentialParserTest {
  @Test
  void absenceAndUnrelatedCookiesGrantNoCandidate() {
    assertThat(BrowserCredentialParser.parse(List.of(), List.of()).isEmpty()).isTrue();
    assertThat(BrowserCredentialParser.parse(List.of(), List.of("theme=dark; other=value")).isEmpty()).isTrue();
  }

  @Test
  void distinctChannelsShareOnlyTheExistingOneWayLookupAndRedactTheirOutput() {
    String value = credential();
    var bearer = BrowserCredentialParser.parse(List.of("Bearer " + value), List.of()).orElseThrow();
    var cookie = BrowserCredentialParser.parse(List.of(), List.of(session(value))).orElseThrow();
    var bootstrap = BrowserCredentialParser.parse(List.of(), List.of(bootstrap(value))).orElseThrow();
    assertThat(bearer.channel()).isEqualTo(BrowserCredentialParser.Channel.BEARER);
    assertThat(cookie.channel()).isEqualTo(BrowserCredentialParser.Channel.BROWSER_COOKIE);
    assertThat(bootstrap.channel()).isEqualTo(BrowserCredentialParser.Channel.BOOTSTRAP);
    for (var candidate : List.of(bearer, cookie, bootstrap)) {
      assertThat(candidate.digest().equals(SessionTokenDigest.digest(value))).isTrue();
      assertThat(candidate.toString().equals("CredentialCandidate[redacted]")).isTrue();
      assertThat(!candidate.toString().contains(value) && !candidate.toString().contains(candidate.digest())).isTrue();
    }
  }

  @Test
  void existingBareAndCaseInsensitiveBearerInputsKeepTheirLookup() {
    String value = credential();
    for (String header : List.of(value, "  bEaReR   " + value + "  ")) {
      var candidate = BrowserCredentialParser.parse(List.of(header), List.of()).orElseThrow();
      assertThat(candidate.channel()).isEqualTo(BrowserCredentialParser.Channel.BEARER);
      assertThat(candidate.digest().equals(SessionTokenDigest.digest(value))).isTrue();
    }
  }

  @Test
  void onlyTheExpectedBootstrapGivesItsValueBackForRenewal() {
    String value = credential(), other = credential();
    var expected = BrowserCredentialParser.parse(List.of(), List.of(bootstrap(value))).orElseThrow();
    assertThat(new String(
      BrowserCredentialParser.bootstrapValue(List.of("theme=dark; " + bootstrap(value)), expected).orElseThrow()))
      .isEqualTo(value);
    assertThat(BrowserCredentialParser.bootstrapValue(List.of(bootstrap(other)), expected)).isEmpty();
    assertThat(BrowserCredentialParser.bootstrapValue(List.of(), expected)).isEmpty();
    var session = BrowserCredentialParser
      .parse(List.of(), List.of(BrowserCredentialParser.SESSION_COOKIE + "=" + value)).orElseThrow();
    assertThat(
      BrowserCredentialParser.bootstrapValue(List.of(BrowserCredentialParser.SESSION_COOKIE + "=" + value), session))
      .isEmpty();
    assertThatThrownBy(
      () -> BrowserCredentialParser.bootstrapValue(List.of(bootstrap(value) + "; " + bootstrap(value)), expected))
      .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void duplicateAuthorizationFieldsAndFoldedAuthorizationAreRejected() {
    String value = credential();
    reject(List.of("Bearer " + value, "Bearer " + value), List.of());
    reject(List.of("Bearer " + value + ", Bearer " + credential()), List.of());
    reject(List.of("Basic " + value), List.of());
    reject(List.of("Bearer "), List.of());
  }

  @Test
  void duplicateRecognizedCookiesAcrossAndWithinFieldsAreNeverChosen() {
    String value = credential();
    reject(List.of(), List.of(session(value), session(value)));
    reject(List.of(), List.of(session(value) + "; " + session(credential())));
    reject(List.of(), List.of(bootstrap(value), bootstrap(value)));
    reject(List.of(), List.of(bootstrap(value) + "; " + bootstrap(credential())));
  }

  @Test
  void mixedSessionBootstrapAndBearerInputsAreAmbiguous() {
    String value = credential();
    reject(List.of("Bearer " + value), List.of(session(value)));
    reject(List.of("Bearer " + value), List.of(bootstrap(value)));
    reject(List.of(), List.of(session(value), bootstrap(credential())));
  }

  @Test
  void paddingLengthQuotesWhitespaceAndNoncanonicalUnusedBitsAreRefused() {
    String value = credential();
    String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    int index = alphabet.indexOf(value.charAt(42));
    // 32 bytes have two unused low bits in the final symbol. A lenient decoder alone accepts these.
    String noncanonical = value.substring(0, 42) + alphabet.charAt(index + 1);
    for (String malformed : List.of(value + "=", value.substring(1), "\"" + value + "\"", value + " ", " " + value,
      value.substring(0, 42) + "!", noncanonical)) {
      reject(List.of(), List.of(session(malformed)));
      reject(List.of(), List.of(bootstrap(malformed)));
    }
    reject(List.of(), List.of(BrowserCredentialParser.SESSION_COOKIE));
    reject(List.of(), List.of(BrowserCredentialParser.SESSION_COOKIE + " =" + value));
  }

  @Test
  void multipleCookieFieldsMayContainOneRecognizedCredentialAndUnrelatedValues() {
    String value = credential();
    var candidate = BrowserCredentialParser
      .parse(List.of(), List.of("theme=dark", "\t" + session(value), "unrelated=ordinary")).orElseThrow();
    assertThat(candidate.channel()).isEqualTo(BrowserCredentialParser.Channel.BROWSER_COOKIE);
    assertThat(candidate.digest().equals(SessionTokenDigest.digest(value))).isTrue();
  }

  @Test
  void controlCharactersNonAsciiAndRecognizedQuotedNamesCannotGrantAuthority() {
    String value = credential();
    reject(List.of("Bearer " + value + "\r\n"), List.of());
    reject(List.of(), List.of("theme=dark\n" + session(value)));
    reject(List.of(), List.of(session(value.substring(0, 42) + "\u00e9")));
    assertThat(BrowserCredentialParser
      .parse(List.of(), List.of("\"" + BrowserCredentialParser.SESSION_COOKIE + "\"=" + value)).isEmpty()).isTrue();
  }

  @Test
  void budgetsAreEnforcedBeforeParsingIncludingBetweenFieldOverhead() {
    assertThat(BrowserCredentialParser.parse(List.of(), List.of("x=" + "a".repeat(8190))).isEmpty()).isTrue();
    reject(List.of(), List.of("x=" + "a".repeat(8191)));
    reject(List.of(), List.of("x=" + "a".repeat(8189), ""));
    reject(List.of(" ".repeat(513)), List.of());
    assertThat(
      BrowserCredentialParser.parse(List.of("Bearer " + credential()), List.of("x=" + "a".repeat(8190))).isPresent())
      .isTrue();
  }

  @Test
  void nullFieldCollectionsAndElementsProduceOnlyTheFixedFailure() {
    reject(null, List.of());
    reject(List.of(), null);
    reject(Arrays.asList((String) null), List.of());
    reject(List.of(), Arrays.asList((String) null));
  }

  private static void reject(List<String> authorization, List<String> cookies) {
    // Failure output must not print the credential-bearing collections.
    assertThatThrownBy(() -> BrowserCredentialParser.parse(authorization, cookies))
      .isInstanceOf(IllegalArgumentException.class).hasMessage("invalid session credentials").hasNoCause();
  }

  private static String session(String value) {
    return BrowserCredentialParser.SESSION_COOKIE + "=" + value;
  }

  private static String bootstrap(String value) {
    return BrowserCredentialParser.BOOTSTRAP_COOKIE + "=" + value;
  }

  private static String credential() {
    byte[] bytes = new byte[32];
    new SecureRandom().nextBytes(bytes);
    try {
      return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    } finally {
      Arrays.fill(bytes, (byte) 0);
    }
  }
}
