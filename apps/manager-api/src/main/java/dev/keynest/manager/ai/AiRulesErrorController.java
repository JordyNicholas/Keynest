package dev.keynest.manager.ai;

import com.fasterxml.jackson.databind.JsonNode;
import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.security.SecurityEventLogger;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Map;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * ADR-0046 §4: reads a website's pasted error. The same transport rules as the rules suggestion: owner from the session
 * first, an 8 KiB JSON body of exactly {@code providerId} and {@code text}, the key in {@code X-Keynest-AI-Key} or
 * {@code "savedKey": true} in its place, fixed error codes and no-store. Any other field is refused, so a request that
 * carries the rules in use, the item or the password never gets further.
 */
@RestController
public class AiRulesErrorController {
  private static final int MAX_BODY = 8 * 1024;
  private final AiRulesErrorService errors;

  public AiRulesErrorController(AiRulesErrorService errors) {
    this.errors = errors;
  }

  @PostMapping(path = ApiPaths.AI_RULES_READ_ERROR, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<AiRulesErrorService.Reading> read(HttpServletRequest request) {
    var user = RequestOwner.require(request);
    errors.requireEnabled();
    JsonNode body = body(request);
    AiKeySource key = AiKeySource.read(request, body, "text");
    AiRulesErrorService.Reading reading;
    AiCallTrace.start();
    try {
      reading = errors.read(user.getId(), body.get("providerId").textValue(), body.get("text").textValue(), key);
    } finally {
      AiRulesSuggestionController.recordCall(request, AiCallTrace.finish());
    }
    request.setAttribute(SecurityEventLogger.AI_RESULT, reading.result());
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(reading);
  }

  private static JsonNode body(HttpServletRequest request) {
    try {
      if (request.getContentType() == null
        || !MediaType.APPLICATION_JSON.isCompatibleWith(MediaType.parseMediaType(request.getContentType())))
        throw new AiFailure(AiFailure.Code.AI_INVALID_REQUEST);
      byte[] body = request.getInputStream().readNBytes(MAX_BODY + 1);
      if (body.length > MAX_BODY)
        throw new AiFailure(AiFailure.Code.AI_REQUEST_TOO_LARGE);
      return AiJson.read(body, AiFailure.Code.AI_INVALID_REQUEST);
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
}
