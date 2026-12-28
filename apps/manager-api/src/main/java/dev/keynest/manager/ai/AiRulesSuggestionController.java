package dev.keynest.manager.ai;

import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.security.SecurityEventLogger;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Collections;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * ADR-0039 §2: rules suggested from the owner's pasted rule text. Same transport rules as the explanation (ADR-0010):
 * owner from the session first, an 8 KiB JSON body of exactly {@code providerId} and {@code text}, the key in
 * {@code X-Keynest-AI-Key}, fixed error codes and no-store.
 */
@RestController
public class AiRulesSuggestionController {
  private final AiRulesSuggestionService suggestions;

  public AiRulesSuggestionController(AiRulesSuggestionService suggestions) {
    this.suggestions = suggestions;
  }

  @PostMapping(path = ApiPaths.AI_RULES_SUGGEST, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<AiRulesSuggestionService.Suggestion> suggest(HttpServletRequest request) {
    var user = RequestOwner.require(request);
    suggestions.requireEnabled();
    try {
      if (request.getContentType() == null
        || !MediaType.APPLICATION_JSON.isCompatibleWith(MediaType.parseMediaType(request.getContentType()))) {
        throw new AiFailure(AiFailure.Code.AI_INVALID_REQUEST);
      }
      byte[] body = request.getInputStream().readNBytes(8193);
      if (body.length > 8192)
        throw new AiFailure(AiFailure.Code.AI_REQUEST_TOO_LARGE);
      var node = AiJson.read(body, AiFailure.Code.AI_INVALID_REQUEST);
      if (!node.isObject() || node.size() != 2 || !node.path("providerId").isTextual()
        || !node.path("text").isTextual()) {
        throw new AiFailure(AiFailure.Code.AI_INVALID_REQUEST);
      }
      var keys = Collections.list(request.getHeaders("X-Keynest-AI-Key"));
      if (keys.size() > 1)
        throw new AiFailure(AiFailure.Code.AI_CREDENTIAL_INVALID);
      AiRulesSuggestionService.Suggestion suggestion;
      AiCallTrace.start();
      try {
        suggestion = suggestions.suggest(user.getId(), node.get("providerId").textValue(), node.get("text").textValue(),
          keys.isEmpty() ? null : keys.getFirst());
      } finally {
        recordCall(request, AiCallTrace.finish());
      }
      request.setAttribute(SecurityEventLogger.AI_RESULT, suggestion.result());
      return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(suggestion);
    } catch (AiFailure failure) {
      throw failure;
    } catch (IOException | IllegalArgumentException ignored) {
      throw new AiFailure(AiFailure.Code.AI_INVALID_REQUEST);
    }
  }

  @ExceptionHandler(AiFailure.class)
  public ResponseEntity<Map<String, String>> failure(AiFailure failure, HttpServletRequest request) {
    request.setAttribute(SecurityEventLogger.AI_RESULT, failure.code().name());
    return ResponseEntity.status(failure.code().status()).cacheControl(CacheControl.noStore())
      .body(Map.of("error", failure.code().name()));
  }

  /** The provider call's fixed numbers for the security event (ADR-0039 §7); nothing when no call was made. */
  static void recordCall(HttpServletRequest request, AiCallTrace.Call call) {
    if (call != null)
      request.setAttribute(SecurityEventLogger.AI_CALL,
        java.util.Map.of("provider_status", (long) call.providerStatus(), "attempts", (long) call.attempts()));
  }
}
