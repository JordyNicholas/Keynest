package dev.keynest.manager.ai;

import dev.keynest.manager.auth.AiKeyConfirmations;
import dev.keynest.manager.auth.AuthenticatedSession;
import dev.keynest.manager.auth.OwnerSessionProof;
import dev.keynest.manager.auth.SessionTransport;
import dev.keynest.manager.auth.UserAccountRepository;
import dev.keynest.manager.config.AiProperties;
import dev.keynest.manager.keyring.VaultKeys;
import dev.keynest.seal.SealAuthenticationException;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static dev.keynest.manager.ai.SavedAiKeyFailure.Code.*;

/**
 * ADR-0041: an owner's own AI provider key, saved on their request, one per provider. It is sealed like the
 * authenticator secret, opened only for one provider call at a time, after this browser session confirmed with a code or
 * a passkey, and never returned, logged or sent to another provider. The keyring's reseal and the cleanup job work
 * whatever the switch says.
 */
@Service
public class SavedAiKeys {
  /** A key nobody used for this long is deleted (ADR-0041 §4). */
  static final Duration UNUSED = Duration.ofDays(90);
  static final Duration USES_WINDOW = Duration.ofDays(7);
  private static final Logger LOG = LoggerFactory.getLogger(SavedAiKeys.class);

  /** A saved key as the owner sees it: never the key or any part of it. */
  public record Summary(String providerId, String providerName, Instant savedAt, Instant lastUsedAt,
    Instant refusedAt) {
  }

  /** About how many times saved keys were used since {@code since}, for all providers together. */
  public record Uses(long count, Instant since) {
  }

  /** A saved key; {@code checked} is false when the provider's answer didn't settle whether it accepts the key. */
  public record Saved(Summary key, boolean checked) {
  }

  /** What a pass over one owner's keys on retiring data keys did (ADR-0026 §3). */
  public record Resealed(int moved, int deleted, int failed) {
  }

  /** A key opened for one provider call. {@link #close()} clears it. */
  record Opened(ProviderCredential credential, UUID ownerId, String providerId, UUID keyId) implements AutoCloseable {
    @Override
    public void close() {
      credential.close();
    }

    @Override
    public String toString() {
      return "OpenedAiKey[redacted]";
    }
  }

  private final AiProperties properties;
  private final Map<String, AiProvider> providers;
  private final AiAdmission admission;
  private final SavedAiKeyStore store;
  private final SavedAiKeySecrets secrets;
  private final VaultKeys keys;
  private final AiKeyConfirmations confirmations;
  private final OwnerSessionProof proof;
  private final UserAccountRepository users;
  private final EntityManager em;
  private final Clock clock;
  private final Duration eventRetention;
  private final TransactionTemplate transaction;

  SavedAiKeys(AiProperties properties, List<AiProvider> providers, AiAdmission admission, SavedAiKeyStore store,
    SavedAiKeySecrets secrets, VaultKeys keys, AiKeyConfirmations confirmations, OwnerSessionProof proof,
    UserAccountRepository users, EntityManager em, Clock clock, PlatformTransactionManager transactions,
    @Value("${keynest.security-events.retention:90d}") Duration eventRetention) {
    this.properties = properties;
    this.providers = providers.stream().collect(Collectors.toUnmodifiableMap(AiProvider::id, Function.identity()));
    this.admission = admission;
    this.store = store;
    this.secrets = secrets;
    this.keys = keys;
    this.confirmations = confirmations;
    this.proof = proof;
    this.users = users;
    this.em = em;
    this.clock = clock;
    this.eventRetention = eventRetention;
    transaction = new TransactionTemplate(transactions);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    transaction.setTimeout(10);
  }

  // ---- account routes ------------------------------------------------------------------------------------------

  /** Whether owners may save and use keys here; listing and removing always work. */
  public boolean offered() {
    return properties.savedKeysOffered();
  }

  public List<Summary> list(UUID owner) {
    return store.usable(owner).stream().map(this::summary).toList();
  }

  public boolean any(UUID owner) {
    return !store.usable(owner).isEmpty();
  }

  /** Approximate: events can be dropped under load, and an operator can keep them for less than seven days. */
  public Uses uses(UUID owner) {
    Instant since = clock.instant().minus(eventRetention.compareTo(USES_WINDOW) < 0 ? eventRetention : USES_WINDOW);
    return new Uses(store.uses(owner, since), since);
  }

  /**
   * Saves or replaces the owner's key (ADR-0041 §4). The session must have proven the password with a code or a passkey
   * in the last five minutes, checked before the one read-only call to the provider and again in the transaction that
   * stores the key.
   */
  public Saved save(AuthenticatedSession session, String providerId, String suppliedKey) {
    if (!offered())
      throw new SavedAiKeyFailure(AI_SAVED_KEYS_DISABLED);
    if (session == null || session.transport() != SessionTransport.BROWSER_COOKIE)
      throw new SavedAiKeyFailure(AI_KEY_SESSION_REQUIRED);
    AiProvider provider = providerId == null ? null : providers.get(providerId);
    if (provider == null || !provider.configured() || !provider.needsKey())
      throw new AiFailure(AiFailure.Code.AI_PROVIDER_UNSUPPORTED);
    try (var credential = new ProviderCredential(suppliedKey)) {
      String verified = currentHash(session);
      requireMaySave(session);
      AiProvider.KeyCheck check;
      try (var lease = admission.acquire(session.ownerId())) {
        check = provider.check(credential);
      }
      if (check == AiProvider.KeyCheck.REFUSED)
        throw new SavedAiKeyFailure(AI_KEY_NOT_ACCEPTED);
      Summary saved = underOwnerLock(session.ownerId(), () -> {
        if (!proof.current(session, verified))
          throw new SavedAiKeyFailure(AI_KEY_SESSION_ENDED);
        return store(session, provider, credential);
      });
      return new Saved(saved, check == AiProvider.KeyCheck.ACCEPTED);
    } catch (AiFailure | SavedAiKeyFailure refused) {
      throw refused;
    } catch (RuntimeException unavailable) {
      // Never log the cause: it may name envelope or SQL details.
      throw new SavedAiKeyFailure(AI_KEY_FAILED);
    }
  }

  private Summary store(AuthenticatedSession session, AiProvider provider, ProviderCredential credential) {
    UUID owner = session.ownerId();
    OffsetDateTime secondFactor = requireMaySave(session);
    Instant now = clock.instant();
    UUID keyId = UUID.randomUUID();
    byte[] plain = credential.toBytes();
    try {
      store.replace(owner, provider.id(), keyId, secrets.seal(owner, keyId, 1, provider.id(), plain), 1, secondFactor,
        now);
    } finally {
      Arrays.fill(plain, (byte) 0);
    }
    return new Summary(provider.id(), provider.name(), now, null, null);
  }

  /** Two-step sign-in on, a fresh password proof, and a key to seal with that isn't the public demo key. */
  private OffsetDateTime requireMaySave(AuthenticatedSession session) {
    OffsetDateTime secondFactor = store.secondFactor(session.ownerId())
      .orElseThrow(() -> new SavedAiKeyFailure(AI_KEY_SECOND_FACTOR_OFF));
    if (!confirmations.maySave(session))
      throw new SavedAiKeyFailure(AI_KEY_PROOF_REQUIRED);
    if (keys.keyringEnabled() && !keys.dataKeyWrites())
      throw new SavedAiKeyFailure(AI_KEY_CUSTODY_NOT_READY);
    if (keys.writesUnderDemoKey())
      throw new SavedAiKeyFailure(AI_KEY_DEMO_KEY);
    return secondFactor;
  }

  /** Removes the owner's key for a provider, whatever the switches are; false when there was none. */
  public boolean remove(UUID owner, String providerId) {
    try {
      return underOwnerLock(owner, () -> store.delete(owner, providerId));
    } catch (RuntimeException unavailable) {
      throw new SavedAiKeyFailure(AI_KEY_FAILED);
    }
  }

  // ---- one provider call -----------------------------------------------------------------------------------------

  /** The checks that need no lock and count nothing, before the request takes a place in the AI limits. */
  void requireReady(AuthenticatedSession session, String providerId) {
    if (!offered())
      throw new AiFailure(AiFailure.Code.AI_SAVED_KEYS_DISABLED);
    if (session == null || session.transport() != SessionTransport.BROWSER_COOKIE)
      throw new AiFailure(AiFailure.Code.AI_KEY_SESSION_REQUIRED);
    if (store.usable(session.ownerId(), providerId).isEmpty())
      throw new AiFailure(AiFailure.Code.AI_SAVED_KEY_MISSING);
    if (confirmations.find(session).filter(found -> found.usesLeft() > 0).isEmpty())
      throw new AiFailure(AiFailure.Code.AI_KEY_CONFIRMATION_REQUIRED);
  }

  /**
   * Checks everything again under the owner lock, counts one use and opens the key (ADR-0041 §5). The use is committed
   * before the provider is called; a key that can't be opened is not counted.
   */
  Opened open(AuthenticatedSession session, String providerId) {
    requireReady(session, providerId);
    String verified;
    try {
      verified = currentHash(session);
    } catch (SavedAiKeyFailure ended) {
      throw new AiFailure(AiFailure.Code.AI_KEY_CONFIRMATION_REQUIRED);
    }
    var opened = new AtomicReference<Opened>();
    try {
      return underOwnerLock(session.ownerId(), () -> {
        if (!proof.current(session, verified) || !confirmations.countUse(session))
          throw new AiFailure(AiFailure.Code.AI_KEY_CONFIRMATION_REQUIRED);
        SavedAiKeyStore.Row row = store.usable(session.ownerId(), providerId)
          .orElseThrow(() -> new AiFailure(AiFailure.Code.AI_SAVED_KEY_MISSING));
        store.used(row, clock.instant());
        byte[] plain;
        try {
          plain = secrets.open(row);
        } catch (RuntimeException unopened) {
          throw new AiFailure(AiFailure.Code.AI_SAVED_KEY_UNAVAILABLE);
        }
        opened.set(new Opened(ProviderCredential.opened(plain), row.ownerId(), row.providerId(), row.keyId()));
        return opened.get();
      });
    } catch (RuntimeException uncommitted) {
      // The caller never gets a key whose use was not committed, so clear it here.
      if (opened.get() != null)
        opened.get().close();
      throw uncommitted;
    }
  }

  /** The provider refused the key ({@code true}) or took it; written only if it is still the saved key. */
  void mark(Opened used, boolean refused) {
    try {
      store.refused(used.ownerId(), used.providerId(), used.keyId(), refused ? clock.instant() : null);
    } catch (RuntimeException unavailable) {
      // The mark only informs the owner; the request's own answer stands.
      LOG.warn("Could not record whether an AI provider accepted a saved key.");
    }
  }

  // ---- the keyring and the cleanup job -----------------------------------------------------------------------------

  /** The data keys the owner's saved keys name; the caller holds the owner lock. */
  public Set<String> dataKeyIdsOf(UUID owner) {
    Set<String> named = new HashSet<>();
    store.all(owner).forEach(row -> VaultKeys.dataKeyIdOf(row.sealedKey()).ifPresent(named::add));
    return named;
  }

  /**
   * Moves the owner's saved keys off retiring data keys, one row per transaction under the owner lock. A row that fails
   * authentication under a data key that did unwrap is deleted, because nothing can open it any more; any other failure
   * keeps the row for a later pass, because an operator may be able to repair the keyring.
   */
  public Resealed resealRetiring(UUID owner) {
    int moved = 0;
    int deleted = 0;
    int failed = 0;
    for (SavedAiKeyStore.Row listed : store.all(owner)) {
      if (!keys.namesRetiringDataKey(owner, listed.sealedKey()))
        continue;
      try {
        switch (underOwnerLock(owner, () -> reseal(owner, listed.providerId()))) {
          case MOVED -> moved++;
          case DELETED -> deleted++;
          case NOTHING -> {
          }
        }
      } catch (RuntimeException failure) {
        // Never log the cause: it may name envelope details.
        failed++;
      }
    }
    if (deleted > 0)
      LOG.warn("{} saved AI provider keys were damaged and are deleted; their owners can save them again.", deleted);
    return new Resealed(moved, deleted, failed);
  }

  private enum Reseal {
    MOVED, DELETED, NOTHING
  }

  private Reseal reseal(UUID owner, String providerId) {
    SavedAiKeyStore.Row row = store.find(owner, providerId).orElse(null);
    if (row == null || !keys.namesRetiringDataKey(owner, row.sealedKey()))
      return Reseal.NOTHING;
    byte[] plain;
    try {
      plain = secrets.open(row);
    } catch (SealAuthenticationException damaged) {
      return store.delete(row) ? Reseal.DELETED : Reseal.NOTHING;
    }
    try {
      long next = row.rowVersion() + 1;
      return store.reseal(row, secrets.seal(owner, row.keyId(), next, providerId, plain), next)
        ? Reseal.MOVED
        : Reseal.NOTHING;
    } finally {
      Arrays.fill(plain, (byte) 0);
    }
  }

  /**
   * Deletes keys nobody used for 90 days, keys saved under a second factor that is no longer active and, with the
   * keyring on, keys that name no data key of their owner (ADR-0041 §3 and §4). Returns how many went.
   */
  int removeUnusable() {
    int deleted = store.deleteUnusedSince(clock.instant().minus(UNUSED)) + store.deleteWithoutTheirSecondFactor();
    if (keys.keyringEnabled())
      for (SavedAiKeyStore.Row row : store.everyRow())
        if (!keys.namesOwnDataKey(row.ownerId(), row.sealedKey()) && store.delete(row))
          deleted++;
    return deleted;
  }

  // ---- internals ---------------------------------------------------------------------------------------------------

  private String currentHash(AuthenticatedSession session) {
    try {
      return proof.readCurrentHash(session);
    } catch (ResponseStatusException ended) {
      throw new SavedAiKeyFailure(AI_KEY_SESSION_ENDED);
    }
  }

  private <T> T underOwnerLock(UUID owner, Supplier<T> work) {
    return transaction.execute(status -> {
      var account = users.findForPolicyUpdate(owner).orElseThrow(() -> new SavedAiKeyFailure(AI_KEY_SESSION_ENDED));
      em.refresh(account, LockModeType.PESSIMISTIC_WRITE);
      return work.get();
    });
  }

  private Summary summary(SavedAiKeyStore.Row row) {
    AiProvider provider = providers.get(row.providerId());
    return new Summary(row.providerId(), provider == null ? row.providerId() : provider.name(), row.savedAt(),
      row.lastUsedAt(), row.refusedAt());
  }
}
