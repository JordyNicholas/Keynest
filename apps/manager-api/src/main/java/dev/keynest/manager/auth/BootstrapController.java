package dev.keynest.manager.auth;

import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.http.BoundedJsonBody;
import dev.keynest.manager.http.ClientIpResolver;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** First-owner bootstrap endpoints (ADR-0023). Both are public; bodies carry fixed codes only. */
@RestController
public class BootstrapController {
  /** Largest accepted setup body (#405); the password may hold 32768 characters, some of them escaped. */
  static final int MAX_BYTES = 400 * 1024;
  private static final Map<String, Integer> FIELDS = Map.of("token", 4096, "email", 4096, "password", 32768);
  private final FirstOwnerBootstrap bootstrap;
  private final ClientIpResolver clients;

  public BootstrapController(FirstOwnerBootstrap bootstrap, ClientIpResolver clients) {
    this.bootstrap = bootstrap;
    this.clients = clients;
  }

  @GetMapping(path = ApiPaths.AUTH_BOOTSTRAP, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Boolean>> status() {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(Map.of("open", bootstrap.isOpen()));
  }

  @PostMapping(path = ApiPaths.AUTH_BOOTSTRAP, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, String>> create(HttpServletRequest http) {
    // ADR-0023 §3: any request while closed is 410, before the body is read. create() re-checks for races.
    if (!bootstrap.isOpen())
      return ResponseEntity.status(HttpStatus.GONE).cacheControl(CacheControl.noStore())
        .body(Map.of("code", "BOOTSTRAP_CLOSED"));
    Map<String, String> body;
    try {
      body = BoundedJsonBody.read(http, MAX_BYTES, FIELDS);
    } catch (BoundedJsonBody.Rejected rejected) {
      if (rejected.rejection() == BoundedJsonBody.Rejection.TOO_LARGE)
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).cacheControl(CacheControl.noStore())
          .body(Map.of("code", "REQUEST_TOO_LARGE"));
      body = null;
    }
    FirstOwnerBootstrap.Outcome outcome = body == null
      ? FirstOwnerBootstrap.Outcome.INVALID_REQUEST
      : bootstrap.create(body.get("token"), body.get("email"), body.get("password"), clients.resolve(http));
    HttpStatus status = switch (outcome) {
      case CREATED -> HttpStatus.CREATED;
      case CLOSED -> HttpStatus.GONE;
      case INVALID_TOKEN -> HttpStatus.FORBIDDEN;
      case INVALID_REQUEST -> HttpStatus.BAD_REQUEST;
    };
    String code = switch (outcome) {
      case CREATED -> "BOOTSTRAP_OWNER_CREATED";
      case CLOSED -> "BOOTSTRAP_CLOSED";
      case INVALID_TOKEN -> "BOOTSTRAP_TOKEN_INVALID";
      case INVALID_REQUEST -> "BOOTSTRAP_INVALID_REQUEST";
    };
    return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Map.of("code", code));
  }
}
