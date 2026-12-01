package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import java.util.Arrays;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

class BrowserCookieWriterTest {
  @Test
  void bootstrapUsesExactHostOnlyAttributesBoundedLifetimeAndConsumesInput() {
    var response = new CapturingResponse();
    char[] value = raw();
    String expected = new String(value);
    BrowserCookieWriter.bootstrap(response, value, 173);
    var headers = response.emitted;
    assertThat(headers.size() == 1 && headers.iterator().next().equals(BrowserCredentialParser.BOOTSTRAP_COOKIE + "="
      + expected + "; Path=/; Secure; HttpOnly; SameSite=Lax; Max-Age=173")).isTrue();
    assertThat(zeroed(value) && response.getContentAsByteArray().length == 0
      && "no-store".equals(response.getHeader("Cache-Control"))).isTrue();
  }
  @Test
  void invalidValueOrLifetimeNeverEmitsAndAlwaysClears() {
    for (int age : new int[]{-1, 0, 301}) {
      char[] value = raw();
      var response = new CapturingResponse();
      assertThat(fixed(() -> BrowserCookieWriter.bootstrap(response, value, age))).isTrue();
      assertThat(zeroed(value) && response.emitted.isEmpty()).isTrue();
    }
    char[] invalid = "malformed".toCharArray();
    var response = new CapturingResponse();
    assertThat(fixed(() -> BrowserCookieWriter.bootstrap(response, invalid, 300))).isTrue();
    assertThat(zeroed(invalid) && response.emitted.isEmpty()).isTrue();
  }
  @Test
  void cleanupExpiresBothExactNamePathHostTuplesWithoutSerializingABody() {
    var response = new CapturingResponse();
    BrowserCookieWriter.expire(response);
    var expected = java.util.Set.of(
      BrowserCredentialParser.SESSION_COOKIE + "=; Path=/; Secure; HttpOnly; SameSite=Lax; Max-Age=0",
      BrowserCredentialParser.BOOTSTRAP_COOKIE + "=; Path=/; Secure; HttpOnly; SameSite=Lax; Max-Age=0");
    assertThat(
      expected.equals(new java.util.HashSet<>(response.emitted)) && response.getContentAsByteArray().length == 0)
      .isTrue();
  }
  @Test
  void privateHeaderFailureLosesItsCauseAndClearsTheBootstrapBuffer() {
    var response = new MockHttpServletResponse() {
      @Override
      public void addHeader(String name, String value) {
        throw new IllegalStateException(java.util.UUID.randomUUID().toString());
      }
    };
    char[] value = raw();
    assertThat(fixed(() -> BrowserCookieWriter.bootstrap(response, value, 300))).isTrue();
    assertThat(zeroed(value)).isTrue();
  }
  @Test
  void committedResponseAndNullResponseRefuseBeforeCookieEmissionAndClear() {
    var committed = new MockHttpServletResponse();
    committed.setCommitted(true);
    for (var response : Arrays.asList(committed, null)) {
      char[] value = raw();
      assertThat(fixed(() -> BrowserCookieWriter.bootstrap(response, value, 300))).isTrue();
      assertThat(zeroed(value)).isTrue();
    }
    assertThat(committed.getHeaders("Set-Cookie").isEmpty()).isTrue();
  }
  private static class CapturingResponse extends MockHttpServletResponse {
    final java.util.List<String> emitted = new java.util.ArrayList<>();
    @Override
    public void addHeader(String name, String value) {
      if ("Set-Cookie".equalsIgnoreCase(name))
        emitted.add(value);
      super.addHeader(name, value);
    }
  }
  private static boolean fixed(Runnable work) {
    try {
      work.run();
      return false;
    } catch (IllegalStateException failure) {
      return "Browser cookie delivery unavailable".equals(failure.getMessage()) && failure.getCause() == null;
    }
  }
  private static char[] raw() {
    byte[] bytes = new byte[32];
    new java.security.SecureRandom().nextBytes(bytes);
    try {
      return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes).toCharArray();
    } finally {
      Arrays.fill(bytes, (byte) 0);
    }
  }
  private static boolean zeroed(char[] value) {
    for (char c : value)
      if (c != '\0')
        return false;
    return true;
  }
}
