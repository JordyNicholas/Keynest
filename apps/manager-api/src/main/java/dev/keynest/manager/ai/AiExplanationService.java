package dev.keynest.manager.ai;

import dev.keynest.manager.config.AiProperties;
import dev.keynest.policy.PasswordPolicy;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
public class AiExplanationService {
  private final AiProperties properties;
  private final Map<String, AiProvider> providers;
  private final PasswordPolicy policy;
  private final AiProviderCalls calls;

  public AiExplanationService(AiProperties properties, List<AiProvider> providers, PasswordPolicy policy,
    AiProviderCalls calls) {
    this.properties = properties;
    this.providers = providers.stream().collect(Collectors.toUnmodifiableMap(AiProvider::id, Function.identity()));
    this.policy = policy;
    this.calls = calls;
  }

  public void requireEnabled() {
    if (!properties.isEnabled())
      throw new AiFailure(AiFailure.Code.AI_DISABLED);
  }

  public Explanation explain(UUID user, String providerId, String policyId, AiKeySource key) {
    requireEnabled();
    AiProvider provider = providers.get(providerId);
    if (provider == null || !provider.configured())
      throw new AiFailure(AiFailure.Code.AI_PROVIDER_UNSUPPORTED);
    if (!PasswordPolicy.DEFAULT_POLICY_ID.equals(policyId))
      throw new AiFailure(AiFailure.Code.AI_POLICY_UNSUPPORTED);
    return calls.call(user, provider, key, credential -> {
      String text = provider.explain(PolicyFacts.from(policy), credential);
      if (text == null || text.isBlank() || text.length() > 4000 || credential.appearsIn(text)) {
        throw new AiFailure(AiFailure.Code.AI_INVALID_OUTPUT);
      }
      return new Explanation(providerId, policyId, text);
    });
  }

  public record Explanation(String providerId, String policyId, String explanation) {
  }
}
