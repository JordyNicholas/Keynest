package dev.keynest.manager.api;

import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.http.ClientIpResolver;
import dev.keynest.manager.auth.AccountVerificationService;
import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.auth.verification.VerificationStore;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
public class VerificationController {
  private static final Map<String, String> ACCEPTED = Map.of("message",
    "If this address can be used, a verification link will arrive. Check your inbox or try again later.");
  private final AccountVerificationService accounts;
  private final ClientIpResolver clients;
  public VerificationController(AccountVerificationService accounts, ClientIpResolver clients) {
    this.accounts = accounts;
    this.clients = clients;
  }

  @PostMapping(path = ApiPaths.REGISTRATION_REQUEST, produces = "application/json")
  public ResponseEntity<Map<String, String>> requestSignup(HttpServletRequest request) {
    try (var input = VerificationHttpInput.read(request, VerificationHttpInput.Operation.REQUEST)) {
      return admission(accounts.requestSignup(input.email, clients.resolve(request)));
    }
  }
  @PostMapping(path = ApiPaths.REGISTRATION_ACTIVATE, produces = "application/json")
  public ResponseEntity<Void> activate(HttpServletRequest request) {
    try (var input = VerificationHttpInput.read(request, VerificationHttpInput.Operation.ACTIVATE)) {
      accounts.activate(input.token, input.password, clients.resolve(request));
      return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }
  }
  @PostMapping(path = ApiPaths.OWNER_VERIFICATION_REQUEST, produces = "application/json")
  public ResponseEntity<Map<String, String>> requestOwner(
    @RequestHeader(value = "Authorization", required = false) String authorization, HttpServletRequest request) {
    // #413 slice 8b: a CSRF-checked browser session uses the typed browser path, bound to that exact session.
    var browser = RequestOwner.browserSession(request);
    try (var input = VerificationHttpInput.read(request, VerificationHttpInput.Operation.OWNER_REQUEST)) {
      return admission(browser != null
        ? accounts.requestOwnerBrowser(browser, input.password, clients.resolve(request))
        : accounts.requestOwner(authorization, input.password, clients.resolve(request)));
    }
  }
  @PostMapping(path = ApiPaths.OWNER_VERIFICATION_CONFIRM, produces = "application/json")
  public ResponseEntity<Void> confirmOwner(
    @RequestHeader(value = "Authorization", required = false) String authorization, HttpServletRequest request) {
    var browser = RequestOwner.browserSession(request);
    try (var input = VerificationHttpInput.read(request, VerificationHttpInput.Operation.CONFIRM)) {
      if (browser != null)
        accounts.confirmOwnerBrowser(browser, input.token);
      else
        accounts.confirmOwner(authorization, input.token);
      return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }
  }
  private ResponseEntity<Map<String, String>> admission(VerificationStore.Admission result) {
    return switch (result) {
      case ACCEPTED, RECIPIENT_LIMIT, INVALID_BINDING ->
        ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(ACCEPTED);
      case CLIENT_LIMIT, GLOBAL_LIMIT ->
        ResponseEntity.status(429).cacheControl(CacheControl.noStore()).body(Map.of("code", "VERIFICATION_BUSY"));
      case CAPACITY -> ResponseEntity.status(503).cacheControl(CacheControl.noStore())
        .body(Map.of("code", "VERIFICATION_UNAVAILABLE"));
    };
  }
  @ExceptionHandler(ResponseStatusException.class)
  ResponseEntity<Map<String, String>> refused(ResponseStatusException failure) {
    int status = failure.getStatusCode().value();
    String code = switch (status) {
      case 400 ->
        "verification link unavailable".equals(failure.getReason()) ? "VERIFICATION_LINK_INVALID" : "INVALID_REQUEST";
      case 401 -> "SESSION_REQUIRED";
      case 403 -> "PASSWORD_VERIFICATION_FAILED";
      case 413 -> "REQUEST_TOO_LARGE";
      case 422 -> "VERIFICATION_ADDRESS_UNSUPPORTED";
      case 429 -> "VERIFICATION_BUSY";
      default -> "VERIFICATION_UNAVAILABLE";
    };
    var builder = PasswordAttemptsLimited.is(failure)
      ? PasswordAttemptsLimited.builder(failure.getHeaders().getFirst("Retry-After"))
      : ResponseEntity.status(status).cacheControl(CacheControl.noStore());
    return builder.body(Map.of("code", code));
  }
  @ExceptionHandler(RuntimeException.class)
  ResponseEntity<Map<String, String>> unavailable(RuntimeException failure) {
    return ResponseEntity.status(503).cacheControl(CacheControl.noStore())
      .body(Map.of("code", "VERIFICATION_UNAVAILABLE"));
  }
}
