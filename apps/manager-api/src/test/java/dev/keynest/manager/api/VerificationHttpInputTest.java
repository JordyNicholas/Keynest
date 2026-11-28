package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

class VerificationHttpInputTest {
  @Test
  void unknownLengthStreamsAreBoundedForEveryOperation() {
    for (var operation : VerificationHttpInput.Operation.values()) {
      var request = new MockHttpServletRequest() {
        @Override
        public long getContentLengthLong() {
          return -1;
        }
        @Override
        public int getContentLength() {
          return -1;
        }
      };
      request.setContentType("application/json");
      request.setContent(new byte[operation.maxBytes + 1]);
      assertThatThrownBy(() -> VerificationHttpInput.read(request, operation)).isInstanceOfSatisfying(
        ResponseStatusException.class, failure -> assertThat(failure.getStatusCode().value()).isEqualTo(413));
    }
  }

  @Test
  void wildcardAndNonJsonMediaTypesNeverBecomeJsonGrants() {
    for (String contentType : new String[]{"application/*", "*/*", "text/plain", "application/x-www-form-urlencoded"}) {
      var request = new MockHttpServletRequest();
      request.setContentType(contentType);
      request.setContent("{\"email\":\"a@example.invalid\"}".getBytes(StandardCharsets.UTF_8));
      assertThatThrownBy(() -> VerificationHttpInput.read(request, VerificationHttpInput.Operation.REQUEST))
        .isInstanceOfSatisfying(ResponseStatusException.class,
          failure -> assertThat(failure.getStatusCode().value()).isEqualTo(400));
    }
  }

  @Test
  void decodedPasswordBoundsApplyAfterEscapingAndFailuresStayFixed() {
    var request = new MockHttpServletRequest();
    request.setContentType("application/json");
    request.setContent(("{\"currentPassword\":\"" + "\\u0061".repeat(32769) + "\"}").getBytes(StandardCharsets.UTF_8));
    assertThatThrownBy(() -> VerificationHttpInput.read(request, VerificationHttpInput.Operation.OWNER_REQUEST))
      .isInstanceOfSatisfying(ResponseStatusException.class, failure -> {
        assertThat(failure.getStatusCode().value()).isEqualTo(400);
        assertThat(failure.getCause()).isNull();
        assertThat(failure.getReason()).isEqualTo("invalid verification request");
      });
  }

  @Test
  void ownedSecretBuffersAreRedactedAndClearedOnClose() {
    byte[] random = new byte[32];
    new SecureRandom().nextBytes(random);
    String proof = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
    var request = new MockHttpServletRequest();
    request.setContentType("application/json");
    request.setContent(("{\"token\":\"" + proof + "\",\"newPassword\":\"Chosen synthetic password!42\"}")
      .getBytes(StandardCharsets.UTF_8));
    var input = VerificationHttpInput.read(request, VerificationHttpInput.Operation.ACTIVATE);
    assertThat(input.toString().equals("VerificationHttpInput[redacted]")).isTrue();
    char[] token = input.token, password = input.password;
    assertThat(token.length).isEqualTo(43);
    input.close();
    boolean cleared = true;
    for (char value : token)
      cleared &= value == '\0';
    for (char value : password)
      cleared &= value == '\0';
    assertThat(cleared).as("owned secret buffers cleared without assertion payloads").isTrue();
  }
}
