package dev.keynest.manager.api;

import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.run.RunSecrets;
import dev.keynest.manager.run.RunTokenFailure;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import static dev.keynest.manager.run.RunTokenFailure.Code.*;

/**
 * ADR-0043 §4: the secrets a run token covers, all of them or none, with the variable each belongs in. The only route a
 * run token works on, and the only credential it takes. The body is empty and every answer is no-store.
 */
@RestController
public class RunSecretsController {
  private final RunSecrets secrets;

  public RunSecretsController(RunSecrets secrets) {
    this.secrets = secrets;
  }

  @PostMapping(path = ApiPaths.RUN_SECRETS, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> secrets(HttpServletRequest request, HttpServletResponse response)
    throws IOException {
    var digest = RunTokenGate.presented(request);
    if (digest.isEmpty()) {
      RunTokenGate.unauthenticated(response);
      return null;
    }
    if (request.getQueryString() != null || request.getInputStream().read() != -1)
      throw new RunTokenFailure(RUN_TOKEN_INVALID_REQUEST);
    var released = secrets.release(digest.orElseThrow()).orElse(null);
    if (released == null) {
      // Unknown, expired, revoked or not what Keynest sealed: the same answer as a malformed token gets.
      RunTokenGate.unauthenticated(response);
      return null;
    }
    // The use is committed with its own event.
    request.setAttribute(SecurityEventFilter.STORED, Boolean.TRUE);
    var body = new RedactedBody()
      .with("token",
        new RedactedBody().with("name", released.tokenName()).with("expiresAt", released.expiresAt().toString()))
      .with("secrets", released.secrets().stream()
        .map(secret -> new RedactedBody().with("name", secret.name()).with("value", secret.value())).toList());
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }

  @ExceptionHandler(RunTokenFailure.class)
  ResponseEntity<Map<String, Object>> failure(RunTokenFailure failure) {
    var body = new RedactedBody().with("error", failure.code().name());
    if (failure.code() == RUN_SECRET_UNAVAILABLE)
      body.put("variables", failure.affected());
    var answer = ResponseEntity.status(failure.code().status()).cacheControl(CacheControl.noStore());
    if (failure.code() == RUN_RATE_LIMITED)
      answer.header(HttpHeaders.RETRY_AFTER, String.valueOf(secrets.retryAfterSeconds()));
    return answer.body(body);
  }
}
