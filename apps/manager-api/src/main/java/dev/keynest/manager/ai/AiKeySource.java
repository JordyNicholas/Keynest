package dev.keynest.manager.ai;

import com.fasterxml.jackson.databind.JsonNode;
import dev.keynest.manager.auth.AuthenticatedSession;
import dev.keynest.manager.auth.RequestOwner;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collections;

/**
 * Which provider key a request uses: the one given with it, or the owner's saved one (ADR-0041 §5). Keynest never falls
 * back from one to the other.
 *
 * @param supplied the key given with this request, or {@code null}
 * @param saved    whether the request asked for the saved key
 * @param session  the browser session that asked, or {@code null} for a bearer session, which can't use a saved key
 */
public record AiKeySource(String supplied, boolean saved, AuthenticatedSession session) {
  static final String HEADER = "X-Keynest-AI-Key";
  private static final String SAVED = "savedKey";

  /** The key given with this request, used once. */
  public static AiKeySource once(String supplied) {
    return new AiKeySource(supplied, false, null);
  }

  @Override
  public String toString() {
    return "AiKeySource[redacted]";
  }

  /**
   * Reads the source from an AI request whose body holds exactly {@code providerId}, the text field {@code field} and
   * optionally {@code savedKey}. {@code "savedKey": true} takes the place of the key header; both together are refused.
   */
  static AiKeySource read(HttpServletRequest request, JsonNode body, String field) {
    boolean named = body.has(SAVED);
    if (!body.isObject() || body.size() != (named ? 3 : 2) || !body.path("providerId").isTextual()
      || !body.path(field).isTextual() || named && !body.get(SAVED).isBoolean())
      throw new AiFailure(AiFailure.Code.AI_INVALID_REQUEST);
    var keys = Collections.list(request.getHeaders(HEADER));
    if (keys.size() > 1)
      throw new AiFailure(AiFailure.Code.AI_CREDENTIAL_INVALID);
    if (!named || !body.get(SAVED).booleanValue())
      return once(keys.isEmpty() ? null : keys.getFirst());
    if (!keys.isEmpty())
      throw new AiFailure(AiFailure.Code.AI_INVALID_REQUEST);
    return new AiKeySource(null, true, RequestOwner.browserSession(request));
  }
}
