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
 * ADR-0045: cleans a pasted breach notice, and reads a cleaned one with the owner's AI provider. The same transport
 * rules as the rules suggestion, with room for a longer text: the owner from the session first, a strict JSON body, the
 * key in {@code X-Keynest-AI-Key} or {@code "savedKey": true} in its place, fixed error codes and no-store.
 */
@RestController
public class AiBreachNoticeController {
  /** 30,000 characters of up to three bytes each, and the JSON around them. */
  private static final int MAX_BODY = 96 * 1024;
  private final AiBreachNoticeService notices;

  public AiBreachNoticeController(AiBreachNoticeService notices) {
    this.notices = notices;
  }

  /** Takes private details out of the text and gives it back. No provider is called. */
  @PostMapping(path = ApiPaths.AI_BREACH_CLEAN, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<AiBreachNoticeService.Prepared> clean(HttpServletRequest request) {
    var user = RequestOwner.require(request);
    notices.requireEnabled();
    JsonNode body = body(request);
    if (!body.isObject() || body.size() != 1 || !body.path("text").isTextual())
      throw new AiFailure(AiFailure.Code.AI_INVALID_REQUEST);
    return ok(notices.clean(user.getId(), body.get("text").textValue()));
  }

  @PostMapping(path = ApiPaths.AI_BREACH_READ, produces = MediaType.APPLICATION_JSON_VALUE)
  public ResponseEntity<AiBreachNoticeService.Reading> read(HttpServletRequest request) {
    var user = RequestOwner.require(request);
    notices.requireEnabled();
    JsonNode body = body(request);
    AiKeySource key = AiKeySource.read(request, body, "text");
    AiBreachNoticeService.Reading reading;
    AiCallTrace.start();
    try {
      reading = notices.read(user.getId(), body.get("providerId").textValue(), body.get("text").textValue(), key);
    } finally {
      AiRulesSuggestionController.recordCall(request, AiCallTrace.finish());
    }
    request.setAttribute(SecurityEventLogger.AI_RESULT, reading.result());
    return ok(reading);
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

  private static <T> ResponseEntity<T> ok(T answer) {
    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(answer);
  }

  @ExceptionHandler(AiFailure.class)
  public ResponseEntity<Map<String, String>> failure(AiFailure failure, HttpServletRequest request) {
    request.setAttribute(SecurityEventLogger.AI_RESULT, failure.code().name());
    return ResponseEntity.status(failure.code().status()).cacheControl(CacheControl.noStore())
      .body(Map.of("error", failure.code().name()));
  }
}
