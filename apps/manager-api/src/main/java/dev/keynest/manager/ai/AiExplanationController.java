package dev.keynest.manager.ai;

import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.security.SecurityEventLogger;
import dev.keynest.manager.auth.RequestOwner;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.util.Collections;
import java.util.Map;

@RestController
public class AiExplanationController {
  private final AiExplanationService explanations;

  public AiExplanationController(AiExplanationService explanations) {
    this.explanations = explanations;
  }

  @PostMapping(path = ApiPaths.AI_EXPLAIN, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<AiExplanationService.Explanation> explain(HttpServletRequest request,
    HttpServletResponse response) {
    response.setHeader("Cache-Control", "no-store");
    // Bearer or, when enabled, CSRF-checked browser cookie (#413 slice 8a); resolved before the body is read.
    var user = RequestOwner.require(request);
    explanations.requireEnabled();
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
        || !node.path("policyId").isTextual()) {
        throw new AiFailure(AiFailure.Code.AI_INVALID_REQUEST);
      }
      var keys = Collections.list(request.getHeaders("X-Keynest-AI-Key"));
      if (keys.size() > 1)
        throw new AiFailure(AiFailure.Code.AI_CREDENTIAL_INVALID);
      AiExplanationService.Explanation explanation;
      AiCallTrace.start();
      try {
        explanation = explanations.explain(user.getId(), node.get("providerId").textValue(),
          node.get("policyId").textValue(), keys.isEmpty() ? null : keys.getFirst());
      } finally {
        AiRulesSuggestionController.recordCall(request, AiCallTrace.finish());
      }
      return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(explanation);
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
}
