package dev.keynest.manager.api;

import dev.keynest.manager.http.ClientIpResolver;
import dev.keynest.manager.auth.BrowserSessionGrant;
import dev.keynest.manager.auth.BrowserSignInService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Optional;
import java.util.function.Supplier;

/** Unwired bootstrap branch. Trusted outer routing/Origin/strict parsing and bounded JSON are prerequisites. */
final class BrowserSignInComponents {
  private final BrowserSignInService signIns;
  private final BrowserCsrfComponents csrf;
  private final ClientIpResolver clients;
  BrowserSignInComponents(BrowserSignInService signIns, BrowserCsrfComponents csrf, ClientIpResolver clients) {
    this.signIns = signIns;
    this.csrf = csrf;
    this.clients = clients;
  }
  Optional<BrowserSessionGrant> signInForBootstrap(HttpServletRequest request, HttpServletResponse response,
    BrowserCredentialParser.Candidate bootstrap, Supplier<Credentials> boundedBody) throws IOException {
    if (request == null || response == null || !"POST".equals(request.getMethod()) || bootstrap == null
      || bootstrap.channel() != BrowserCredentialParser.Channel.BOOTSTRAP || boundedBody == null)
      throw new IllegalArgumentException("Invalid browser sign-in context");
    if (!csrf.verify(request, response, bootstrap))
      return Optional.empty();
    Credentials body;
    try {
      body = boundedBody.get();
      if (body == null)
        throw new IllegalArgumentException("Missing browser credentials");
    } catch (RuntimeException failure) {
      response.setStatus(400);
      response.setContentType("application/json");
      response.getWriter().write("{\"error\":\"invalid_credentials_request\"}");
      return Optional.empty();
    }
    return Optional.of(signIns.signIn(body.email(), body.password(), clients.resolve(request), bootstrap.digest(),
      () -> csrf.sessionNonce(request)));
  }
  record Credentials(String email, String password) {
    @Override
    public String toString() {
      return "BrowserCredentials[redacted]";
    }
  }
}
