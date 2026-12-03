package dev.keynest.manager.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.keynest.manager.http.ClientIpResolver;
import dev.keynest.manager.config.RateLimitProperties;
import jakarta.servlet.ServletInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/** ADR-0023 §3 and #405: closed setup answers 410 without reading the body; open setup bounds it. */
class BootstrapControllerBodyTest {
  private final FirstOwnerBootstrap bootstrap = mock(FirstOwnerBootstrap.class);
  private final BootstrapController controller = new BootstrapController(bootstrap,
    new ClientIpResolver(new RateLimitProperties()));

  private static MockHttpServletRequest request(String body, long declared) {
    var request = new MockHttpServletRequest("POST", "/fixture") {
      @Override
      public long getContentLengthLong() {
        return declared;
      }
    };
    request.setContentType("application/json");
    request.setContent(body.getBytes(StandardCharsets.UTF_8));
    return request;
  }

  /** A request whose body must never be touched. */
  private static MockHttpServletRequest unreadable() {
    return new MockHttpServletRequest("POST", "/fixture") {
      @Override
      public ServletInputStream getInputStream() {
        throw new AssertionError("body read while setup is closed");
      }

      @Override
      public long getContentLengthLong() {
        return 10L * 1024 * 1024;
      }

      @Override
      public String getContentType() {
        return "text/plain";
      }
    };
  }

  @Test
  void closedSetupIsGoneForAnyBodyWithoutReadingIt() {
    when(bootstrap.isOpen()).thenReturn(false);
    var response = controller.create(unreadable());
    assertThat(response.getStatusCode().value()).isEqualTo(410);
    assertThat(response.getBody()).isEqualTo(Map.of("code", "BOOTSTRAP_CLOSED"));
    assertThat(controller.create(request("{\"unexpected\":1}", 16)).getStatusCode().value()).isEqualTo(410);
    verify(bootstrap, never()).create(any(), any(), any(), any());
  }

  @Test
  void openSetupMapsMalformedAndOversizedBodies() {
    when(bootstrap.isOpen()).thenReturn(true);
    var malformed = controller.create(request("{\"unexpected\":\"x\"}", 18));
    assertThat(malformed.getStatusCode().value()).isEqualTo(400);
    assertThat(malformed.getBody()).isEqualTo(Map.of("code", "BOOTSTRAP_INVALID_REQUEST"));
    var oversized = controller.create(request("{}", BootstrapController.MAX_BYTES + 1L));
    assertThat(oversized.getStatusCode().value()).isEqualTo(413);
    assertThat(oversized.getBody()).isEqualTo(Map.of("code", "REQUEST_TOO_LARGE"));
    verify(bootstrap, never()).create(any(), any(), any(), any());
  }
}
