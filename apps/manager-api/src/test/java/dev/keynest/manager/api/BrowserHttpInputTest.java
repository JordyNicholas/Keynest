package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

class BrowserHttpInputTest {
  @Test
  void strictShapesClearBorrowedValuesAndRedactDescriptions() throws Exception {
    for (var shape : BrowserHttpInput.Shape.values()) {
      var values = new java.util.HashMap<String, String>();
      for (String name : shape.fields)
        values.put(name, name.equals("email") ? "fixture@example.invalid" : UUID.randomUUID().toString());
      // The code step takes the challenge with exactly one of its proofs.
      if (shape == BrowserHttpInput.Shape.SECOND_FACTOR || shape == BrowserHttpInput.Shape.UNLOCK) {
        values.remove("recoveryCode");
        values.remove("passkey");
      }
      char[] borrowed = null;
      try (var input = BrowserHttpInput
        .read(request(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsBytes(values)), shape)) {
        assertThat("BrowserHttpInput[redacted]".equals(input.toString())).isTrue();
        if (!values.isEmpty()) {
          String key = values.keySet().iterator().next();
          borrowed = input.value(key);
          assertThat(Arrays.equals(borrowed, values.get(key).toCharArray())).isTrue();
        }
        if (shape == BrowserHttpInput.Shape.LOGIN)
          assertThat("BrowserCredentials[redacted]".equals(input.credentials().toString())).isTrue();
      }
      if (borrowed != null)
        assertThat(zeroed(borrowed)).isTrue();
    }
  }
  @Test
  void unknownDuplicateNullNestedMissingAndTrailingFieldsAreRefusedWithoutDiagnosticCauses() {
    for (String body : new String[]{"", "[]", "null", "{", "{}{}", "{\"extra\":\"x\"}", "{\"email\":\"x\"}",
      "{\"email\":null,\"password\":\"x\"}", "{\"email\":{},\"password\":\"x\"}",
      "{\"email\":\"x\",\"password\":\"x\",\"password\":\"y\"}", "{\"email\":\"x\",\"password\":\"\"}"})
      assertThat(refused(request(body.getBytes(StandardCharsets.UTF_8)), BrowserHttpInput.Shape.LOGIN, 400)).isTrue();
    for (String body : new String[]{"{\"challenge\":\"c\"}", "{\"code\":\"123456\"}",
      "{\"challenge\":\"c\",\"code\":\"123456\",\"recoveryCode\":\"r\"}", "{\"challenge\":\"c\",\"password\":\"x\"}",
      "{\"challenge\":\"c\",\"code\":\"123456\",\"passkey\":\"{}\"}", "{\"passkey\":\"{}\"}"})
      assertThat(refused(request(body.getBytes(StandardCharsets.UTF_8)), BrowserHttpInput.Shape.SECOND_FACTOR, 400))
        .isTrue();
    assertThat(refused(request("{\"x\":\"y\"}".getBytes(StandardCharsets.UTF_8)), BrowserHttpInput.Shape.EMPTY, 400))
      .isTrue();
  }
  @Test
  void smallBodiesAreBoundedByActualBytesEvenWithoutAContentLength() {
    var oversized = request((" ".repeat(255) + "{}").getBytes(StandardCharsets.UTF_8));
    assertThat(refused(oversized, BrowserHttpInput.Shape.EMPTY, 413)).isTrue();
    var unknownLength = new MockHttpServletRequest("POST", "/internal") {
      @Override
      public long getContentLengthLong() {
        return -1;
      }
    };
    unknownLength.setContentType("application/json");
    unknownLength.setContent(new byte[257]);
    assertThat(refused(unknownLength, BrowserHttpInput.Shape.EMPTY, 413)).isTrue();
    var bounded = request((" ".repeat(254) + "{}").getBytes(StandardCharsets.UTF_8));
    try (var ignored = BrowserHttpInput.read(bounded, BrowserHttpInput.Shape.EMPTY)) {
      assertThat(true).isTrue();
    }
  }
  @Test
  void stringAndEmailLimitsApplyBeforePasswordWork() throws Exception {
    for (var pair : new int[][]{{321, 1}, {1, 32769}}) {
      byte[] bytes = new com.fasterxml.jackson.databind.ObjectMapper()
        .writeValueAsBytes(Map.of("email", "x".repeat(pair[0]), "password", "x".repeat(pair[1])));
      try {
        assertThat(refused(request(bytes), BrowserHttpInput.Shape.LOGIN, 400)).isTrue();
      } finally {
        Arrays.fill(bytes, (byte) 0);
      }
    }
  }
  @Test
  void utf8AndEscapedUnicodeRejectMalformedSequencesButPreserveValidPasswords() throws Exception {
    byte[] invalid = new byte[]{'{', '"', 'e', 'm', 'a', 'i', 'l', '"', ':', '"', (byte) 0xc0, (byte) 0xaf, '"', '}'};
    assertThat(refused(request(invalid), BrowserHttpInput.Shape.LOGIN, 400)).isTrue();
    String escaped = "{\"email\":\"fixture@example.invalid\",\"password\":\"\\uD800\"}";
    assertThat(refused(request(escaped.getBytes(StandardCharsets.UTF_8)), BrowserHttpInput.Shape.LOGIN, 400)).isTrue();
    String candidate = UUID.randomUUID() + "\uD83D\uDD10";
    byte[] bytes = new com.fasterxml.jackson.databind.ObjectMapper()
      .writeValueAsBytes(Map.of("email", "fixture@example.invalid", "password", candidate));
    try (var input = BrowserHttpInput.read(request(bytes), BrowserHttpInput.Shape.LOGIN)) {
      assertThat(Arrays.equals(candidate.toCharArray(), input.value("password"))).isTrue();
    } finally {
      Arrays.fill(bytes, (byte) 0);
    }
  }
  @Test
  void privateIoDiagnosticsQueriesAndUnsupportedContentTypesAreSanitized() {
    var broken = new MockHttpServletRequest() {
      @Override
      public jakarta.servlet.ServletInputStream getInputStream() {
        throw new IllegalStateException(UUID.randomUUID().toString());
      }
    };
    broken.setContentType("application/json");
    assertThat(refused(broken, BrowserHttpInput.Shape.LOGIN, 400)).isTrue();
    var query = request("{}".getBytes(StandardCharsets.UTF_8));
    query.setQueryString("x=y");
    assertThat(refused(query, BrowserHttpInput.Shape.EMPTY, 400)).isTrue();
    var form = request("{}".getBytes(StandardCharsets.UTF_8));
    form.setContentType("text/plain");
    assertThat(refused(form, BrowserHttpInput.Shape.EMPTY, 415)).isTrue();
  }
  @Test
  void closedInputsRefuseFurtherBorrowing() {
    var input = BrowserHttpInput.read(request("{\"currentPassword\":\"synthetic\"}".getBytes(StandardCharsets.UTF_8)),
      BrowserHttpInput.Shape.REVOKE);
    input.close();
    boolean fixed = false;
    try {
      input.value("currentPassword");
    } catch (IllegalStateException failure) {
      fixed = "Browser request value unavailable".equals(failure.getMessage());
    }
    assertThat(fixed).isTrue();
  }
  private static MockHttpServletRequest request(byte[] content) {
    var request = new MockHttpServletRequest("POST", "/internal");
    request.setContentType("application/json");
    request.setContent(content);
    return request;
  }
  private static boolean refused(MockHttpServletRequest request, BrowserHttpInput.Shape shape, int status) {
    try (var ignored = BrowserHttpInput.read(request, shape)) {
      return false;
    } catch (ResponseStatusException failure) {
      return failure.getStatusCode().value() == status && failure.getCause() == null;
    }
  }
  private static boolean zeroed(char[] value) {
    for (char c : value)
      if (c != '\0')
        return false;
    return true;
  }
}
