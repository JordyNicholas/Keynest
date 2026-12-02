package dev.keynest.manager.auth;

import dev.keynest.manager.api.ApiPaths;
import dev.keynest.manager.api.ClientIpResolver;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** First-owner bootstrap endpoints (ADR-0023). Both are public; bodies carry fixed codes only. */
@RestController
public class BootstrapController {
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
  public ResponseEntity<Map<String, String>> create(@RequestBody BootstrapRequest request, HttpServletRequest http) {
    FirstOwnerBootstrap.Outcome outcome = request == null
      ? FirstOwnerBootstrap.Outcome.INVALID_REQUEST
      : bootstrap.create(request.token(), request.email(), request.password(), clients.resolve(http));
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

  public record BootstrapRequest(String token, String email, String password) {
    @Override
    public String toString() {
      return "BootstrapRequest[redacted]";
    }
  }
}
