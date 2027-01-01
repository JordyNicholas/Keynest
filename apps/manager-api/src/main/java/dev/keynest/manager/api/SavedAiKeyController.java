package dev.keynest.manager.api;

import dev.keynest.manager.ai.AiFailure;
import dev.keynest.manager.ai.SavedAiKeyFailure;
import dev.keynest.manager.ai.SavedAiKeys;
import dev.keynest.manager.auth.AiKeyConfirmationService;
import dev.keynest.manager.auth.AiKeyConfirmations;
import dev.keynest.manager.auth.AuthenticatedSession;
import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.auth.csrf.BrowserCsrfState;
import dev.keynest.manager.auth.secondfactor.SecondFactorService;
import dev.keynest.manager.config.AiOffer;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.http.BoundedJsonBody;
import dev.keynest.manager.security.SecurityEventLogger;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import static dev.keynest.manager.ai.SavedAiKeyFailure.Code.*;

/**
 * The owner's saved AI provider keys (ADR-0041 §4 and §5): list, save, remove, and the confirmation that lets this
 * browser session use them. No answer ever holds a key or part of one, and every answer is no-store. Listing and
 * removing work with a bearer session too, and whatever the switches are.
 */
@RestController
public class SavedAiKeyController {
  private static final int MAX_BYTES = 1024;
  private static final int PASSWORD_MAX = 32768;
  private static final int CODE_MAX = 16;
  private static final int PROVIDER_MAX = 32;
  private static final Pattern PROVIDER = Pattern.compile("[a-z0-9-]{1,32}");
  private static final String KEY_HEADER = "X-Keynest-AI-Key";

  private final SavedAiKeys keys;
  private final AiKeyConfirmationService confirmation;
  private final AiKeyConfirmations confirmations;
  private final SecondFactorService secondFactors;
  private final AiOffer offer;
  private final BrowserCsrfComponents csrf;

  public SavedAiKeyController(SavedAiKeys keys, AiKeyConfirmationService confirmation, AiKeyConfirmations confirmations,
    SecondFactorService secondFactors, AiOffer offer, BrowserCsrfState csrf) {
    this.keys = keys;
    this.confirmation = confirmation;
    this.confirmations = confirmations;
    this.secondFactors = secondFactors;
    this.offer = offer;
    this.csrf = new BrowserCsrfComponents(csrf);
  }

  @GetMapping(path = ApiPaths.ACCOUNT_AI_KEYS, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> list(HttpServletRequest request) {
    UUID owner = RequestOwner.require(request).getId();
    AuthenticatedSession browser = RequestOwner.browserSession(request);
    boolean available = keys.offered() && browser != null;
    var uses = keys.uses(owner);
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("available", available);
    body.put("secondFactor", secondFactors.active(owner));
    body.put("providers", available ? offer.providers() : List.of());
    body.put("keys", keys.list(owner).stream().map(SavedAiKeyController::summary).toList());
    body.put("uses", uses.count());
    body.put("usesSince", uses.since().toString());
    body.put("confirmation", available ? confirmed(browser) : null);
    return noStore(body);
  }

  /** Saves or replaces the key in {@code X-Keynest-AI-Key} after one read-only check at the provider. */
  @PostMapping(path = ApiPaths.ACCOUNT_AI_KEYS, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> save(HttpServletRequest request) {
    RequestOwner.require(request);
    AuthenticatedSession browser = RequestOwner.browserSession(request);
    String providerId = read(request, MAX_BYTES, Map.of("providerId", PROVIDER_MAX)).get("providerId");
    if (providerId == null)
      throw new SavedAiKeyFailure(AI_KEY_INVALID_REQUEST);
    var supplied = Collections.list(request.getHeaders(KEY_HEADER));
    if (supplied.size() > 1)
      throw new AiFailure(AiFailure.Code.AI_CREDENTIAL_INVALID);
    var saved = keys.save(browser, providerId, supplied.isEmpty() ? null : supplied.getFirst());
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("key", summary(saved.key()));
    body.put("checked", saved.checked());
    return noStore(body);
  }

  @PostMapping(path = ApiPaths.ACCOUNT_AI_KEY_REMOVE, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> remove(HttpServletRequest request,
    @PathVariable("providerId") String providerId) {
    UUID owner = RequestOwner.require(request).getId();
    if (!PROVIDER.matcher(providerId).matches())
      throw new SavedAiKeyFailure(AI_KEY_INVALID_REQUEST);
    if (!keys.remove(owner, providerId))
      throw new SavedAiKeyFailure(AI_SAVED_KEY_MISSING);
    return noStore(Map.of("removed", true));
  }

  /**
   * Confirms this browser session with an authenticator code or a passkey, and with the password when the owner is about
   * to save a key. A right answer replaces the session: a new cookie and CSRF value, as a password change does.
   */
  @PostMapping(path = ApiPaths.ACCOUNT_AI_KEYS_CONFIRM, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<Map<String, Object>> confirm(HttpServletRequest request, HttpServletResponse response) {
    UUID owner = RequestOwner.require(request).getId();
    AuthenticatedSession browser = RequestOwner.browserSession(request);
    if (!keys.offered())
      throw new SavedAiKeyFailure(AI_SAVED_KEYS_DISABLED);
    if (browser == null)
      throw new SavedAiKeyFailure(AI_KEY_SESSION_REQUIRED);
    var body = read(request, SecondFactorController.MAX_BYTES,
      Map.of("password", PASSWORD_MAX, "code", CODE_MAX, "passkey", SecondFactorController.PASSKEY_MAX));
    String code = body.get("code");
    String passkey = body.get("passkey");
    String password = body.get("password");
    if ((code == null) == (passkey == null) || code != null && !code.matches("[0-9]{6}")
      || password != null && password.isEmpty())
      throw new SavedAiKeyFailure(AI_KEY_INVALID_REQUEST);
    if (passkey != null)
      request.setAttribute(SecurityEventFilter.ACTION, SecurityEventLogger.Action.AI_KEY_CONFIRM_PASSKEY);
    if (password == null && !keys.any(owner))
      throw new AiFailure(AiFailure.Code.AI_SAVED_KEY_MISSING);
    char[] secret = password == null ? null : password.toCharArray();
    AiKeyConfirmationService.Result result;
    try {
      result = confirmation.confirm(browser, secret, code, passkey, () -> csrf.sessionNonce(request));
    } finally {
      if (secret != null)
        Arrays.fill(secret, '\0');
    }
    if (result.outcome() != AiKeyConfirmationService.Outcome.CONFIRMED)
      return refused(result);
    var issued = BrowserCookieWriter.session(response, result.grant().orElseThrow());
    var masked = csrf.presentation(request, response,
      new BrowserCredentialParser.Candidate(BrowserCredentialParser.Channel.BROWSER_COOKIE, issued.digest()));
    // The replacement committed; discovery through the browser bootstrap recovers a missing presentation.
    if (masked.isEmpty())
      throw new SavedAiKeyFailure(AI_KEY_FAILED);
    Map<String, Object> answer = new LinkedHashMap<>();
    answer.put("csrf", masked.orElseThrow());
    answer.put("expiresAt", issued.expiresAt().toString());
    answer.put("confirmation", confirmed(issued));
    return noStore(answer);
  }

  private Map<String, Object> confirmed(AuthenticatedSession session) {
    return confirmations.find(session).map(found -> {
      Map<String, Object> body = new LinkedHashMap<>();
      body.put("until", found.until().toString());
      body.put("usesLeft", found.usesLeft());
      body.put("saveUntil", text(found.saveUntil()));
      return body;
    }).orElse(null);
  }

  private static Map<String, Object> summary(SavedAiKeys.Summary key) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("providerId", key.providerId());
    body.put("providerName", key.providerName());
    body.put("savedAt", key.savedAt().toString());
    body.put("lastUsedAt", text(key.lastUsedAt()));
    body.put("refusedAt", text(key.refusedAt()));
    return body;
  }

  private static String text(Instant value) {
    return value == null ? null : value.toString();
  }

  private static ResponseEntity<Map<String, Object>> refused(AiKeyConfirmationService.Result result) {
    return switch (result.outcome()) {
      case WRONG_PASSWORD -> error(403, "AI_KEY_PASSWORD_INCORRECT");
      case WRONG_CODE -> error(403, "AI_KEY_CODE_INCORRECT");
      case WRONG_PASSKEY -> error(403, "AI_KEY_PASSKEY_INCORRECT");
      case CODE_ALREADY_USED -> error(403, "AI_KEY_CODE_ALREADY_USED");
      case PASSKEY_REQUIRED -> error(403, "AI_KEY_PASSKEY_REQUIRED");
      case CLOSED -> error(403, "AI_KEY_CONFIRMATION_CLOSED");
      case SECOND_FACTOR_OFF -> error(409, AI_KEY_SECOND_FACTOR_OFF.name());
      case SESSION_REQUIRED -> error(401, AI_KEY_SESSION_ENDED.name());
      case BUSY -> error(503, "AI_KEY_PASSWORD_BUSY");
      case LIMITED -> PasswordAttemptsLimited.builder(result.retryAfter()).body(Map.of("error", "RATE_LIMITED"));
      case CONFIRMED, UNAVAILABLE -> error(503, AI_KEY_FAILED.name());
    };
  }

  private static Map<String, String> read(HttpServletRequest request, int maxBytes, Map<String, Integer> fields) {
    try {
      return BoundedJsonBody.read(request, maxBytes, fields);
    } catch (BoundedJsonBody.Rejected rejected) {
      throw new SavedAiKeyFailure(rejected.rejection() == BoundedJsonBody.Rejection.TOO_LARGE
        ? AI_KEY_REQUEST_TOO_LARGE
        : AI_KEY_INVALID_REQUEST);
    }
  }

  private static ResponseEntity<Map<String, Object>> noStore(Map<String, Object> body) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
  }

  private static ResponseEntity<Map<String, Object>> error(int status, String code) {
    return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(Map.of("error", code));
  }

  @ExceptionHandler(SavedAiKeyFailure.class)
  ResponseEntity<Map<String, Object>> failure(SavedAiKeyFailure failure) {
    return error(failure.code().status(), failure.code().name());
  }

  @ExceptionHandler(AiFailure.class)
  ResponseEntity<Map<String, Object>> failure(AiFailure failure) {
    return error(failure.code().status(), failure.code().name());
  }
}
