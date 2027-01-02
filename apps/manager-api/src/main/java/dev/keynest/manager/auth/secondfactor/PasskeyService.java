package dev.keynest.manager.auth.secondfactor;

import dev.keynest.manager.helper.HelperEndings;
import dev.keynest.manager.runtoken.RunTokens;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static dev.keynest.manager.auth.secondfactor.SecondFactorFailure.Code.*;

/**
 * The passkey account routes (ADR-0034 §5): list, the step-up check, adding, renaming and removing a passkey, and the
 * Passkey required switch. Browser sessions only; the caller passes the session's stored digest, to which every
 * challenge is bound, and re-proves the session (and the password, where a route needs it) inside the transaction.
 * Passkeys count only while two-step sign-in is on.
 */
@Service
public class PasskeyService {
  /** One passkey as the Account page shows it: never a key or a credential ID. */
  public record Summary(UUID id, String name, Instant createdAt, Instant lastUsedAt, boolean backedUp) {
  }

  /** The owner's passkeys and whether Passkey required is on. */
  public record Listing(boolean required, List<Summary> passkeys) {
    public Listing {
      passkeys = List.copyOf(passkeys);
    }
  }

  private final SecondFactorService secondFactors;
  private final PasskeyCeremonies ceremonies;
  private final PasskeyStore store;
  private final PasskeySettings settings;
  private final JdbcTemplate jdbc;
  private final Clock clock;
  private final RunTokens runTokens;
  private final HelperEndings helpers;

  PasskeyService(SecondFactorService secondFactors, PasskeyCeremonies ceremonies, PasskeyStore store,
    PasskeySettings settings, JdbcTemplate jdbc, Clock clock, RunTokens runTokens, HelperEndings helpers) {
    this.helpers = helpers;
    this.runTokens = runTokens;
    this.secondFactors = secondFactors;
    this.ceremonies = ceremonies;
    this.store = store;
    this.settings = settings;
    this.jdbc = jdbc;
    this.clock = clock;
  }

  /** Whether passkeys work on this installation (ADR-0034 §2). */
  public boolean available() {
    return settings.enabled();
  }

  @Transactional(readOnly = true, timeout = 10)
  public Listing list(UUID owner) {
    requireAvailable();
    return new Listing(store.required(owner), store.list(owner).stream().map(PasskeyService::summary).toList());
  }

  /**
   * Request options for one later step from this session: unlock, adding a passkey, the switch, new recovery codes,
   * turning two-step sign-in off, saving or using an AI provider key (ADR-0041 §5), making a run token (ADR-0043 §5), or
   * approving an AI agent (ADR-0044 §4). The challenge works only for that step, this session and the current password.
   */
  public Map<String, Object> check(UUID owner, String sessionDigest, String purpose, Runnable authorizationCheck) {
    requireAvailable();
    PasskeyStore.Purpose step = stepUpPurpose(purpose);
    return secondFactors.inOwnerTransaction(owner, authorizationCheck, account -> {
      secondFactors.requireActive(owner);
      return ceremonies.issueRequest(owner, step, PasskeyCeremonies.sessionBinding(sessionDigest),
        account.getPasswordHash(), clock.instant().plusMillis(PasskeyVerifier.TIMEOUT_MILLIS));
    });
  }

  /**
   * Creation options for adding a passkey. The caller proved the password; this needs a current authenticator code or
   * a passkey, and only a passkey while Passkey required is on.
   */
  public Map<String, Object> creationOptions(UUID owner, String sessionDigest, SecondFactorService.Proof proof,
    Runnable authorizationCheck) {
    requireAvailable();
    Objects.requireNonNull(sessionDigest, "sessionDigest");
    if (proof.count() != 1 || proof.recoveryCode() != null)
      throw new SecondFactorFailure(SECOND_FACTOR_INVALID_REQUEST);
    return secondFactors.inOwnerTransaction(owner, authorizationCheck, account -> {
      SecondFactorStore.Factor factor = secondFactors.requireActive(owner);
      if (store.count(owner) >= PasskeyCeremonies.MAX_PASSKEYS)
        throw new SecondFactorFailure(PASSKEY_LIMIT);
      secondFactors.proveStepUp(factor, account, proof, sessionDigest, PasskeyStore.Purpose.ADD);
      return ceremonies.issueCreation(owner, PasskeyCeremonies.sessionBinding(sessionDigest), account.getPasswordHash(),
        account.getEmail());
    });
  }

  /** Verifies the browser's registration response for this session's challenge and stores the passkey. */
  public Summary add(UUID owner, String sessionDigest, String name, String credential, Runnable authorizationCheck) {
    requireAvailable();
    Objects.requireNonNull(sessionDigest, "sessionDigest");
    String cleanName = name(name);
    if (credential == null)
      throw new SecondFactorFailure(SECOND_FACTOR_INVALID_REQUEST);
    return secondFactors.inOwnerTransaction(owner, authorizationCheck, account -> {
      Instant turnedOn = secondFactors.requireActive(owner).confirmedAt();
      if (store.count(owner) >= PasskeyCeremonies.MAX_PASSKEYS)
        throw new SecondFactorFailure(PASSKEY_LIMIT);
      PasskeyVerifier.NewPasskey verified = ceremonies.register(owner, PasskeyCeremonies.sessionBinding(sessionDigest),
        account.getPasswordHash(), credential);
      if (store.credentialTaken(verified.credentialId()))
        throw SecondFactorFailure.spent(PASSKEY_ALREADY_ADDED);
      // Never before two-step sign-in was turned on, even with a clock that runs behind another instance's: an earlier
      // passkey doesn't count.
      Instant now = clock.instant();
      Instant added = now.isBefore(turnedOn) ? turnedOn : now;
      var passkey = new PasskeyStore.Passkey(UUID.randomUUID(), owner, verified.credentialId(), verified.publicKey(),
        verified.algorithm(), verified.signCount(), verified.transports(), verified.aaguid(), verified.backupEligible(),
        verified.backedUp(), verified.uvInitialized(), cleanName, added, null);
      store.insert(passkey);
      secondFactors.endAiKeyConfirmations(owner);
      return summary(passkey);
    });
  }

  public Summary rename(UUID owner, UUID id, String name, Runnable authorizationCheck) {
    requireAvailable();
    String cleanName = name(name);
    return secondFactors.inOwnerTransaction(owner, authorizationCheck, account -> {
      if (store.find(owner, id).isEmpty() || !store.rename(owner, id, cleanName))
        throw new SecondFactorFailure(PASSKEY_NOT_FOUND);
      return summary(store.find(owner, id).orElseThrow());
    });
  }

  /** Removes one passkey; the caller proved the password. The last one stays while Passkey required is on. */
  public void remove(UUID owner, UUID id, Runnable authorizationCheck) {
    requireAvailable();
    secondFactors.inOwnerTransaction(owner, authorizationCheck, account -> {
      if (store.find(owner, id).isEmpty())
        throw new SecondFactorFailure(PASSKEY_NOT_FOUND);
      if (store.required(owner) && store.count(owner) <= 1)
        throw new SecondFactorFailure(PASSKEY_LAST_REQUIRED);
      store.delete(owner, id);
      // ADR-0047 §7: without a passkey there is no one to approve a run.
      if (store.count(owner) == 0)
        helpers.endAll(owner);
      secondFactors.endAiKeyConfirmations(owner);
      return null;
    });
  }

  /**
   * Turns Passkey required on (the password and a passkey; every other session of the owner is signed out, since it
   * may have been made with a code) or off (the password and a passkey or a recovery code). The caller proved the
   * password; {@code sessionDigest} is the acting session, which stays.
   */
  public void setRequired(UUID owner, String sessionDigest, boolean required, SecondFactorService.Proof proof,
    Runnable authorizationCheck) {
    requireAvailable();
    Objects.requireNonNull(sessionDigest, "sessionDigest");
    if (proof.count() != 1 || proof.code() != null || required && proof.recoveryCode() != null)
      throw new SecondFactorFailure(
        proof.code() != null ? SECOND_FACTOR_PASSKEY_REQUIRED : SECOND_FACTOR_INVALID_REQUEST);
    String recovery = proof.recoveryCode() == null
      ? null
      : RecoveryCodes.normalize(proof.recoveryCode())
        .orElseThrow(() -> new SecondFactorFailure(SECOND_FACTOR_INVALID_REQUEST));
    secondFactors.inOwnerTransaction(owner, authorizationCheck, account -> {
      SecondFactorStore.Factor factor = secondFactors.requireActive(owner);
      if (recovery != null)
        secondFactors.useRecoveryCode(owner, recovery);
      else
        secondFactors.proveStepUp(factor, account, proof, sessionDigest, PasskeyStore.Purpose.REQUIRED);
      store.setRequired(owner, required);
      if (required) {
        // Challenges issued before the switch, such as adding a passkey after a code, end with it.
        jdbc.update("DELETE FROM passkey_ceremonies WHERE owner_id = ?", owner);
        jdbc.update("DELETE FROM auth_sessions WHERE user_id = ? AND token_digest <> ?", owner, sessionDigest);
        // ADR-0043 §5: and the owner's run tokens.
        runTokens.endAll(owner);
        // ADR-0047 §7: and their helpers and permissions to ask.
        helpers.endAll(owner);
      }
      // After the sessions, the order in which the cleanup of expired sessions reaches both tables.
      secondFactors.endAiKeyConfirmations(owner);
      return null;
    });
  }

  private void requireAvailable() {
    if (!settings.enabled())
      throw new SecondFactorFailure(PASSKEY_UNAVAILABLE);
  }

  private static PasskeyStore.Purpose stepUpPurpose(String purpose) {
    if (purpose == null)
      throw new SecondFactorFailure(SECOND_FACTOR_INVALID_REQUEST);
    return switch (purpose) {
      case "unlock" -> PasskeyStore.Purpose.UNLOCK;
      case "add" -> PasskeyStore.Purpose.ADD;
      case "required" -> PasskeyStore.Purpose.REQUIRED;
      case "recovery-codes" -> PasskeyStore.Purpose.RECOVERY_CODES;
      case "disable" -> PasskeyStore.Purpose.DISABLE;
      case "ai-key-save" -> PasskeyStore.Purpose.AI_KEY_SAVE;
      case "ai-key-use" -> PasskeyStore.Purpose.AI_KEY_USE;
      case "run-token" -> PasskeyStore.Purpose.RUN_TOKEN;
      case "agent-approve" -> PasskeyStore.Purpose.AGENT_APPROVE;
      default -> throw new SecondFactorFailure(SECOND_FACTOR_INVALID_REQUEST);
    };
  }

  /** A name of 1 to 64 characters after trimming, with no control characters. */
  static String name(String name) {
    if (name == null)
      throw new SecondFactorFailure(SECOND_FACTOR_INVALID_REQUEST);
    String trimmed = name.strip();
    if (trimmed.isEmpty() || trimmed.codePointCount(0, trimmed.length()) > 64 || trimmed.length() > 64
      || trimmed.codePoints().anyMatch(c -> Character.isISOControl(c) || Character.getType(c) == Character.FORMAT))
      throw new SecondFactorFailure(SECOND_FACTOR_INVALID_REQUEST);
    return trimmed;
  }

  private static Summary summary(PasskeyStore.Passkey passkey) {
    return new Summary(passkey.id(), passkey.name(), passkey.createdAt(), passkey.lastUsedAt(), passkey.backedUp());
  }
}
