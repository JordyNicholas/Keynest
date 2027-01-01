package dev.keynest.manager.api;

import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

/** The answer when too many wrong passwords or codes were given: 429, {@code RATE_LIMITED} and a bounded Retry-After. */
final class PasswordAttemptsLimited {
  private PasswordAttemptsLimited() {
  }

  static boolean is(ResponseStatusException refused) {
    return refused.getStatusCode().value() == 429;
  }

  static ResponseEntity<Map<String, String>> answer(ResponseStatusException refused) {
    return builder(refused.getHeaders().getFirst(HttpHeaders.RETRY_AFTER)).body(Map.of("code", "RATE_LIMITED"));
  }

  /** 429 with {@code retry}, which may be missing, as Retry-After; the caller adds its route's own body. */
  static ResponseEntity.BodyBuilder builder(String retry) {
    var builder = ResponseEntity.status(429).cacheControl(CacheControl.noStore());
    if (retry != null && retry.matches("[1-9][0-9]{0,5}"))
      builder.header(HttpHeaders.RETRY_AFTER, retry);
    return builder;
  }
}
