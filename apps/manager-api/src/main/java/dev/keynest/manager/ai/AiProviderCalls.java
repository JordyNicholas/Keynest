package dev.keynest.manager.ai;

import dev.keynest.manager.security.SecurityEventLogger;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.stereotype.Component;

/**
 * One provider call within the AI request limits, with the key given for it or with the owner's saved key (ADR-0041 §5).
 * A saved key is opened last, after every check and after admission, and is cleared as soon as the call ends.
 */
@Component
public class AiProviderCalls {
  private final AiAdmission admission;
  private final SavedAiKeys saved;
  private final SecurityEventLogger events;

  public AiProviderCalls(AiAdmission admission, SavedAiKeys saved, SecurityEventLogger events) {
    this.admission = admission;
    this.saved = saved;
    this.events = events;
  }

  <T> T call(UUID owner, AiProvider provider, AiKeySource source, Function<ProviderCredential, T> call) {
    boolean ownServer = provider.ownServer() != null;
    // A key given to a server that needs none is refused, not dropped: its owner thinks it is used.
    if (!provider.needsKey() && (source.saved() || source.supplied() != null))
      throw new AiFailure(AiFailure.Code.AI_INVALID_REQUEST);
    try {
      if (!source.saved()) {
        try (
          var credential = provider.needsKey() ? new ProviderCredential(source.supplied()) : ProviderCredential.none();
          var lease = admission.acquire(owner, ownServer)) {
          return call.apply(credential);
        }
      }
      saved.requireReady(source.session(), provider.id());
      try (var lease = admission.acquire(owner, ownServer); var opened = saved.open(source.session(), provider.id())) {
        return callWithSaved(owner, opened, call);
      }
    } catch (AiFailure failure) {
      throw failure;
    } catch (RuntimeException ignored) {
      throw new AiFailure(AiFailure.Code.AI_UNAVAILABLE);
    }
  }

  private <T> T callWithSaved(UUID owner, SavedAiKeys.Opened opened, Function<ProviderCredential, T> call) {
    int status = AiFailure.Code.AI_UNAVAILABLE.status();
    try {
      T answer = call.apply(opened.credential());
      status = 200;
      saved.mark(opened, false);
      return answer;
    } catch (AiFailure failure) {
      status = failure.code().status();
      if (failure.code() == AiFailure.Code.AI_PROVIDER_AUTH_FAILED)
        saved.mark(opened, true);
      throw failure;
    } finally {
      // The use was counted before the call, so it is recorded however the call ended; the event names no provider.
      events.record(SecurityEventLogger.Action.AI_KEY_USE, status, owner);
    }
  }
}
