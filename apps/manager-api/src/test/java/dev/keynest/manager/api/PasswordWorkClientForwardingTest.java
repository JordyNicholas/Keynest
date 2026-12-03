package dev.keynest.manager.api;

import dev.keynest.manager.http.ClientIpResolver;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import dev.keynest.manager.auth.AccountVerificationService;
import dev.keynest.manager.auth.BootstrapController;
import dev.keynest.manager.auth.FirstOwnerBootstrap;
import dev.keynest.manager.config.RateLimitProperties;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/**
 * Controllers for unauthenticated password work must forward the resolved client, so the service books the work in
 * that client's bucket rather than the shared fallback (#395).
 */
class PasswordWorkClientForwardingTest {
  private static final String CLIENT = "198.51.100.57";
  private final ClientIpResolver clients = new ClientIpResolver(new RateLimitProperties());

  private static MockHttpServletRequest request(String json) {
    var request = new MockHttpServletRequest("POST", "/fixture");
    request.setRemoteAddr(CLIENT);
    request.setContentType("application/json");
    request.setContent(json.getBytes(StandardCharsets.UTF_8));
    return request;
  }

  @Test
  void firstOwnerSetupForwardsTheResolvedClient() {
    var bootstrap = mock(FirstOwnerBootstrap.class);
    when(bootstrap.isOpen()).thenReturn(true);
    when(bootstrap.create(any(), any(), any(), any())).thenReturn(FirstOwnerBootstrap.Outcome.CREATED);
    var controller = new BootstrapController(bootstrap, clients);
    var response = controller.create(request("{\"token\":\"" + "t".repeat(43)
      + "\",\"email\":\"owner@example.invalid\",\"password\":\"synthetic password value\"}"));
    assertThat(response.getStatusCode().value()).isEqualTo(201);
    verify(bootstrap).create(any(), any(), any(), eq(CLIENT));
  }

  @Test
  void signupActivationForwardsTheResolvedClient() {
    var accounts = mock(AccountVerificationService.class);
    var controller = new VerificationController(accounts, clients);
    var response = controller
      .activate(request("{\"token\":\"" + "t".repeat(43) + "\",\"newPassword\":\"synthetic password value\"}"));
    assertThat(response.getStatusCode().value()).isEqualTo(204);
    verify(accounts).activate(any(char[].class), any(char[].class), eq(CLIENT));
  }
}
