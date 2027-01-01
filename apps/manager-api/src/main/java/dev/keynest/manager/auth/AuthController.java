package dev.keynest.manager.auth;

import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.http.BoundedJsonBody;
import dev.keynest.manager.http.ClientIpResolver;
import dev.keynest.manager.security.SecurityEventLogger;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping(path = ApiPaths.AUTH, produces = MediaType.APPLICATION_JSON_VALUE)
public class AuthController {

  private final AuthService authService;
  private final ClientIpResolver clients;

  public AuthController(AuthService authService, ClientIpResolver clients) {
    this.authService = authService;
    this.clients = clients;
  }

  @PostMapping("/register")
  public ResponseEntity<Map<String, String>> register() {
    return ResponseEntity.status(HttpStatus.GONE).cacheControl(CacheControl.noStore())
      .body(Map.of("code", "REGISTRATION_REQUIRES_VERIFICATION"));
  }

  /** Largest accepted sign-in body; a password may hold 32768 characters, some of them escaped (#405). */
  static final int LOGIN_MAX_BYTES = 400 * 1024;
  // The email cap is loose on purpose: it is trimmed first, and longer values keep AuthService's generic 401.
  private static final Map<String, Integer> LOGIN_FIELDS = Map.of("email", 4096, "password", 32768);

  @PostMapping("/login")
  public ResponseEntity<?> login(HttpServletRequest http) {
    Map<String, String> body;
    try {
      body = BoundedJsonBody.read(http, LOGIN_MAX_BYTES, LOGIN_FIELDS);
    } catch (BoundedJsonBody.Rejected rejected) {
      boolean tooLarge = rejected.rejection() == BoundedJsonBody.Rejection.TOO_LARGE;
      return ResponseEntity.status(tooLarge ? HttpStatus.PAYLOAD_TOO_LARGE : HttpStatus.BAD_REQUEST)
        .cacheControl(CacheControl.noStore())
        .body(Map.of("code", tooLarge ? "REQUEST_TOO_LARGE" : "LOGIN_INVALID_REQUEST"));
    }
    // Absent or null fields keep the generic 401 from AuthService.
    String email = body.get("email");
    var result = authService.signIn(email == null ? null : email.trim(), body.get("password"), clients.resolve(http));
    // The sign-in finished, so its event names the account; a step that still needs a code does not.
    if (result instanceof AuthService.AuthResponse session)
      http.setAttribute(SecurityEventLogger.ACTOR, session.userId());
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(switch (result) {
      case AuthService.AuthResponse session -> session;
      case AuthService.SecondFactorRequired challenge -> Map.of("secondFactorRequired", true, "challenge",
        challenge.challenge(), "expiresAt", challenge.expiresAt().toString());
    });
  }

  @PostMapping("/logout")
  public Map<String, String> logout(@RequestHeader(value = "Authorization", required = false) String authorization) {
    authService.logout(authorization);
    return Map.of("status", "ok");
  }

  @PostMapping("/me")
  public Map<String, Object> me(@RequestHeader("Authorization") String authorization) {
    UserAccount user = authService.requireUser(authorization);
    return Map.of("userId", user.getId(), "email", user.getEmail(), "emailVerified", user.isEmailVerified());
  }

}
