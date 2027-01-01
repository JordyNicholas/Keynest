package dev.keynest.manager.api;

import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.auth.secondfactor.SecondFactorService;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.run.RunTokenFailure;
import dev.keynest.manager.run.RunTokenService;
import dev.keynest.manager.runtoken.RunTokens;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import static dev.keynest.manager.run.RunTokenFailure.Code.*;

/**
 * The owner's run tokens (ADR-0043 §5): list, make and revoke. The token itself is in one answer only, the one that made
 * it. Listing and revoking work with a bearer session too, and whatever the switch is. Every answer is no-store.
 */
@RestController
public class RunTokenController {
  private final RunTokenService tokens;
  private final SecondFactorService secondFactors;

  public RunTokenController(RunTokenService tokens, SecondFactorService secondFactors) {
    this.tokens = tokens;
    this.secondFactors = secondFactors;
  }

  @GetMapping(path = ApiPaths.ACCOUNT_RUN_TOKENS, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> list(HttpServletRequest request) {
    UUID owner = RequestOwner.require(request).getId();
    var body = new RedactedBody();
    body.put("available", tokens.offered() && RequestOwner.browserSession(request) != null);
    body.put("secondFactor", secondFactors.active(owner));
    body.put("limit", RunTokens.MAX_PER_OWNER);
    body.put("tokens", tokens.list(owner).stream().map(RunTokenController::listed).toList());
    return noStore(body);
  }

  /** Makes a token after the account password and, with two-step sign-in on, a code or a passkey. */
  @PostMapping(path = ApiPaths.ACCOUNT_RUN_TOKENS, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> create(HttpServletRequest request) {
    RequestOwner.require(request);
    var browser = RequestOwner.browserSession(request);
    if (!tokens.offered())
      throw new RunTokenFailure(RUN_TOKENS_DISABLED);
    if (browser == null)
      throw new RunTokenFailure(RUN_TOKEN_SESSION_REQUIRED);
    RunTokens.Issued issued;
    try (var body = RunTokenRequest.read(request)) {
      issued = tokens.create(browser, body.password, body.answer, body.details, body.days);
    }
    // The token is committed with its own event.
    request.setAttribute(SecurityEventFilter.STORED, Boolean.TRUE);
    var answer = new RedactedBody();
    answer.put("token", issued.token());
    answer.put("details", listed(issued.listed()));
    return noStore(answer);
  }

  @PostMapping(path = ApiPaths.ACCOUNT_RUN_TOKEN_REVOKE, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> revoke(HttpServletRequest request, @PathVariable("id") UUID id) {
    tokens.revoke(RequestOwner.require(request).getId(), id);
    request.setAttribute(SecurityEventFilter.STORED, Boolean.TRUE);
    return noStore(Map.of("revoked", true));
  }

  /** {@code readable} is false when the token's details can't be opened; such a token doesn't work either. */
  private static Map<String, Object> listed(RunTokens.Listed token) {
    var details = token.details();
    var body = new RedactedBody();
    body.put("id", token.tokenId().toString());
    body.put("readable", details != null);
    body.put("name", details == null ? null : details.name());
    body.put("variables", details == null
      ? List.of()
      : details.variables().stream()
        .map(variable -> new RedactedBody().with("name", variable.name()).with("itemId", variable.itemId().toString()))
        .toList());
    body.put("createdAt", token.createdAt().toString());
    body.put("expiresAt", token.expiresAt().toString());
    body.put("lastUsedAt", token.lastUsedAt() == null ? null : token.lastUsedAt().toString());
    body.put("uses", token.uses());
    return body;
  }

  private static ResponseEntity<Map<String, Object>> noStore(Map<String, Object> body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }

  @ExceptionHandler(RunTokenFailure.class)
  ResponseEntity<Map<String, Object>> failure(RunTokenFailure failure) {
    var body = new RedactedBody();
    body.put("error", failure.code().name());
    if (failure.code() == RUN_TOKEN_ITEMS_REFUSED)
      body.put("items", failure.affected());
    var builder = failure.code() == RATE_LIMITED
      ? PasswordAttemptsLimited.builder(failure.retryAfter())
      : ResponseEntity.status(failure.code().status()).cacheControl(CacheControl.noStore());
    return builder.body(body);
  }
}
