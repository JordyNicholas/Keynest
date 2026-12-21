package dev.keynest.manager.api;

import dev.keynest.manager.http.ClientIpResolver;
import dev.keynest.manager.auth.BrowserSessionGrant;
import dev.keynest.manager.auth.BrowserSignInService;
import dev.keynest.manager.auth.SecondFactorSignIn;
import dev.keynest.manager.auth.secondfactor.SecondFactorService;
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
  private final SecondFactorSignIn codeSteps;
  BrowserSignInComponents(BrowserSignInService signIns, BrowserCsrfComponents csrf, ClientIpResolver clients,
    SecondFactorSignIn codeSteps) {
    this.codeSteps = codeSteps;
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
  /**
   * The code step (ADR-0029 §3) on the same bootstrap credential and CSRF as the password step. The body is the
   * challenge with exactly one of a code and a recovery code; any other shape is the fixed 400.
   */
  Optional<SecondFactorSignIn.BrowserCompleted> completeSecondFactor(HttpServletRequest request,
    HttpServletResponse response, BrowserCredentialParser.Candidate bootstrap) throws IOException {
    if (request == null || response == null || !"POST".equals(request.getMethod()) || bootstrap == null
      || bootstrap.channel() != BrowserCredentialParser.Channel.BOOTSTRAP)
      throw new IllegalArgumentException("Invalid browser code step context");
    if (!csrf.verify(request, response, bootstrap))
      return Optional.empty();
    BrowserHttpInput input;
    try {
      input = BrowserHttpInput.read(request, BrowserHttpInput.Shape.SECOND_FACTOR);
    } catch (RuntimeException failure) {
      response.setStatus(400);
      response.setContentType("application/json");
      response.getWriter().write("{\"error\":\"invalid_second_factor_request\"}");
      return Optional.empty();
    }
    try (input) {
      var proof = new SecondFactorService.Proof(input.optional("code"), input.optional("recoveryCode"),
        input.optional("passkey"));
      return Optional.of(codeSteps.completeBrowser(input.optional("challenge"), proof, clients.resolve(request),
        bootstrap.digest(), () -> csrf.sessionNonce(request)));
    }
  }

  record Credentials(String email, String password) {
    @Override
    public String toString() {
      return "BrowserCredentials[redacted]";
    }
  }
}
