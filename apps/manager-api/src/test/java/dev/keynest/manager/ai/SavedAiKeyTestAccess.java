package dev.keynest.manager.ai;

import org.springframework.context.ApplicationContext;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

/** Test access to what {@code SavedAiKeyMaintenance} and the store do, without a browser session. */
public final class SavedAiKeyTestAccess {
  private SavedAiKeyTestAccess() {
  }

  public static int removeUnusable(SavedAiKeys keys) {
    return keys.removeUnusable();
  }

  /** Seals and stores {@code key} as a save does, under the key the server writes with now. */
  public static void store(ApplicationContext context, UUID owner, String provider, String key, Instant secondFactor) {
    UUID keyId = UUID.randomUUID();
    var users = context.getBean(dev.keynest.manager.auth.UserAccountRepository.class);
    new TransactionTemplate(context.getBean(PlatformTransactionManager.class)).executeWithoutResult(status -> {
      users.findForPolicyUpdate(owner).orElseThrow();
      byte[] sealed = context.getBean(SavedAiKeySecrets.class).seal(owner, keyId, 1, provider,
        key.getBytes(StandardCharsets.UTF_8));
      context.getBean(SavedAiKeyStore.class).replace(owner, provider, keyId, sealed, 1,
        OffsetDateTime.ofInstant(secondFactor, ZoneOffset.UTC), Instant.now());
    });
  }

  /** The key as the server opens it for a provider call. */
  public static String opened(ApplicationContext context, UUID owner, String provider) {
    var row = context.getBean(SavedAiKeyStore.class).find(owner, provider).orElseThrow();
    return new String(context.getBean(SavedAiKeySecrets.class).open(row), StandardCharsets.UTF_8);
  }
}
