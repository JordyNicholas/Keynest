package dev.keynest.manager.auth.secondfactor;

import dev.keynest.manager.auth.SessionTransport;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.auth.UserAccountRepository;
import dev.keynest.manager.helper.HelperEndings;
import dev.keynest.manager.runtoken.RunTokens;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import static dev.keynest.manager.auth.secondfactor.SecondFactorFailure.Code.*;

/**
 * The Manager second factor (ADR-0029): setup, confirmation, status, recovery codes, turning it off, and the sign-in
 * challenge between the password step and the code step. Account operations run in their own transaction under the
 * owner lock, after the caller's fresh session and credential check; sign-in steps run inside the caller's
 * owner-locked transaction. No secret, code, challenge or digest is ever logged or returned twice.
 */
@Service
public class SecondFactorService {
  static final Duration PENDING_LIFETIME = Duration.ofMinutes(10);
  static final Duration CHALLENGE_LIFETIME = Duration.ofMinutes(5);
  static final int CHALLENGE_ATTEMPTS = 5;
  /** Live challenges kept per owner; issuing one more removes the one that expires first. */
  static final int MAX_CHALLENGES_PER_OWNER = 5;
  static final String ISSUER = "Keynest";
  private static final int CHALLENGE_BYTES = 32;

  /**
   * What the status route says. Never the secret. {@code passkeysAvailable} says whether passkeys work on this
   * installation (ADR-0034 §2); {@code passkeyRequired} whether the switch is on and enforced.
   */
  public record Status(boolean enabled, Instant enabledAt, int recoveryCodesLeft, boolean passkeysAvailable,
    int passkeys, boolean passkeyRequired) {
  }

  /** How a step was proven, for its security event (ADR-0034 §7). */
  public enum Method {
    NONE, CODE, RECOVERY_CODE, PASSKEY
  }

  /** At most one of the three proofs a step may take; the caller checks the shape it accepts. */
  public record Proof(String code, String recoveryCode, String passkey) {
    public static final Proof NONE = new Proof(null, null, null);

    int count() {
      return (code == null ? 0 : 1) + (recoveryCode == null ? 0 : 1) + (passkey == null ? 0 : 1);
    }

    @Override
    public String toString() {
      return "SecondFactorProof[redacted]";
    }
  }

  /** A pending setup: the secret as an {@code otpauth://} URI and as Base32 text, shown once. */
  public record Setup(String otpauthUri, String secret, Instant expiresAt) {
    @Override
    public String toString() {
      return "SecondFactorSetup[redacted]";
    }
  }

  /** Recovery codes, shown once. */
  public record RecoveryCodesIssued(List<String> recoveryCodes) {
    public RecoveryCodesIssued {
      recoveryCodes = List.copyOf(recoveryCodes);
    }

    @Override
    public String toString() {
      return "RecoveryCodes[redacted]";
    }
  }

  /**
   * A sign-in challenge: the value goes to the client once; only its digest is stored. On the browser transport, an
   * owner with passkeys also gets passkey request options for the same step (ADR-0034 §5), and
   * {@code passkeyRequired} tells the Web that a code will not be taken.
   */
  public record IssuedChallenge(String challenge, Instant expiresAt, java.util.Map<String, Object> passkeyOptions,
    boolean passkeyRequired) {
    public IssuedChallenge {
      passkeyOptions = passkeyOptions == null ? null : java.util.Map.copyOf(passkeyOptions);
    }

    public IssuedChallenge(String challenge, Instant expiresAt) {
      this(challenge, expiresAt, null, false);
    }

    @Override
    public String toString() {
      return "SecondFactorChallenge[redacted]";
    }
  }

  /** The verdict of a sign-in code step. */
  public enum Verdict {
    /** The authenticator code was right: issue the session. */
    ACCEPTED,
    /** A recovery code was right and is now used: issue the session. */
    ACCEPTED_RECOVERY,
    /** A passkey was right (ADR-0034): issue the session. */
    ACCEPTED_PASSKEY,
    /** A wrong code: one attempt on the challenge and one failure in the sign-in budget. */
    WRONG_CODE,
    /** No live challenge for this owner, transport and password, or the second factor is off. Not a guess. */
    REFUSED
  }

  private final SecondFactorStore store;
  private final SecondFactorSecrets secrets;
  private final UserAccountRepository users;
  private final EntityManager em;
  private final JdbcTemplate jdbc;
  private final Clock clock;
  private final SecureRandom random = new SecureRandom();
  private final TransactionTemplate transaction;
  private final PasskeyCeremonies passkeys;
  private final RunTokens runTokens;
  private final HelperEndings helpers;

  SecondFactorService(SecondFactorStore store, SecondFactorSecrets secrets, UserAccountRepository users,
    EntityManager em, JdbcTemplate jdbc, Clock clock, PlatformTransactionManager transactions,
    PasskeyCeremonies passkeys, RunTokens runTokens, HelperEndings helpers) {
    this.helpers = helpers;
    this.runTokens = runTokens;
    this.passkeys = passkeys;
    this.store = store;
    this.secrets = secrets;
    this.users = users;
    this.em = em;
    this.jdbc = jdbc;
    this.clock = clock;
    transaction = new TransactionTemplate(transactions);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setTimeout(30);
  }

  // ---- account routes ------------------------------------------------------------------------------------------

  @Transactional(readOnly = true, timeout = 10)
  public Status status(UUID owner) {
    Optional<SecondFactorStore.Factor> factor = store.find(owner).filter(SecondFactorStore.Factor::active);
    boolean available = passkeys.enabled();
    return factor
      .map(f -> new Status(true, f.confirmedAt(), store.unusedRecoveryCodes(owner), available,
        available ? passkeys.count(owner) : 0, passkeys.required(owner)))
      .orElseGet(() -> new Status(false, null, 0, available, 0, false));
  }

  /**
   * Creates a pending secret, replacing an earlier pending one. Refused while the second factor is on: the owner turns
   * it off first. {@code authorizationCheck} re-checks the session and the verified password inside the transaction.
   */
  public Setup setup(UUID owner, Runnable authorizationCheck) {
    return inOwnerTransaction(owner, authorizationCheck, account -> {
      Optional<SecondFactorStore.Factor> existing = store.find(owner);
      if (existing.filter(SecondFactorStore.Factor::active).isPresent())
        throw new SecondFactorFailure(SECOND_FACTOR_ALREADY_ON);
      long version = existing.map(f -> f.rowVersion() + 1).orElse(1L);
      byte[] secret = new byte[Totp.SECRET_BYTES];
      random.nextBytes(secret);
      try {
        Instant now = clock.instant();
        Instant expires = now.plus(PENDING_LIFETIME);
        store.putPending(owner, secrets.seal(owner, secret, version), version, now, expires);
        String encoded = Base32.encode(secret);
        return new Setup(otpauthUri(account.getEmail(), encoded), encoded, expires);
      } finally {
        Arrays.fill(secret, (byte) 0);
      }
    });
  }

  /**
   * Turns the pending secret on with a code from it, returns ten recovery codes once, and signs out every other session
   * of the owner, which were created with the password alone. The acting session ({@code keepSessionDigest}) stays.
   */
  public RecoveryCodesIssued confirm(UUID owner, String code, String keepSessionDigest, Runnable authorizationCheck) {
    // A null digest would make the sign-out below match no session at all.
    Objects.requireNonNull(keepSessionDigest, "keepSessionDigest");
    if (!Totp.wellFormed(code))
      throw new SecondFactorFailure(SECOND_FACTOR_INVALID_REQUEST);
    return inOwnerTransaction(owner, authorizationCheck, account -> {
      SecondFactorStore.Factor factor = store.find(owner)
        .orElseThrow(() -> new SecondFactorFailure(SECOND_FACTOR_SETUP_REQUIRED));
      if (factor.active())
        throw new SecondFactorFailure(SECOND_FACTOR_ALREADY_ON);
      Instant now = clock.instant();
      if (!factor.pendingExpiresAt().isAfter(now))
        throw new SecondFactorFailure(SECOND_FACTOR_SETUP_REQUIRED);
      long step = match(factor, code, now);
      if (step < 0)
        throw new SecondFactorFailure(SECOND_FACTOR_CODE_INVALID);
      if (!store.activate(owner, factor.rowVersion(), step, now))
        throw new SecondFactorFailure(SECOND_FACTOR_SETUP_REQUIRED);
      List<String> codes = replaceRecoveryCodes(owner);
      jdbc.update("DELETE FROM second_factor_challenges WHERE owner_id = ?", owner);
      // ADR-0034 §1 and §9: turning it on starts with no passkeys, even ones a previous release left behind.
      jdbc.update("DELETE FROM passkey_ceremonies WHERE owner_id = ?", owner);
      jdbc.update("DELETE FROM account_passkeys WHERE owner_id = ?", owner);
      // ADR-0041 §4: so do saved AI provider keys, which work only with the second factor they were saved under.
      jdbc.update("DELETE FROM account_ai_keys WHERE owner_id = ?", owner);
      jdbc.update("DELETE FROM auth_sessions WHERE user_id = ? AND token_digest <> ?", owner, keepSessionDigest);
      // ADR-0043 §5: and so do run tokens, as with everything that signs the owner out elsewhere.
      runTokens.endAll(owner);
      helpers.endAll(owner);
      return new RecoveryCodesIssued(codes);
    });
  }

  /**
   * Replaces every recovery code; needs the password (checked by the caller) and a current authenticator code, or a
   * passkey from this browser session ({@code sessionDigest}). With Passkey required on, only the passkey (ADR-0034 §1).
   */
  public RecoveryCodesIssued regenerateRecoveryCodes(UUID owner, Proof proof, String sessionDigest,
    Runnable authorizationCheck) {
    if (proof.count() != 1 || proof.recoveryCode() != null || proof.code() != null && !Totp.wellFormed(proof.code())
      || proof.passkey() != null && sessionDigest == null)
      throw new SecondFactorFailure(SECOND_FACTOR_INVALID_REQUEST);
    return inOwnerTransaction(owner, authorizationCheck, account -> {
      SecondFactorStore.Factor factor = requireActive(owner);
      proveStepUp(factor, account, proof, sessionDigest, PasskeyStore.Purpose.RECOVERY_CODES);
      store.endAiKeyConfirmations(owner);
      return new RecoveryCodesIssued(replaceRecoveryCodes(owner));
    });
  }

  /**
   * Turns the second factor off and deletes the secret, the recovery codes, the passkeys and any challenge. Needs the
   * password (checked by the caller) and a current authenticator code, an unused recovery code, or a passkey from this
   * browser session. With Passkey required on, a code is not taken (ADR-0034 §1). Sessions stay.
   */
  public Method disable(UUID owner, Proof proof, String sessionDigest, Runnable authorizationCheck) {
    if (proof.count() != 1 || proof.code() != null && !Totp.wellFormed(proof.code())
      || proof.passkey() != null && sessionDigest == null)
      throw new SecondFactorFailure(SECOND_FACTOR_INVALID_REQUEST);
    Optional<String> recovery = recovery(proof);
    return inOwnerTransaction(owner, authorizationCheck, account -> {
      SecondFactorStore.Factor factor = requireActive(owner);
      Method method;
      if (proof.recoveryCode() != null) {
        useRecoveryCode(owner, recovery.orElseThrow());
        method = Method.RECOVERY_CODE;
      } else
        method = proveStepUp(factor, account, proof, sessionDigest, PasskeyStore.Purpose.DISABLE);
      store.deleteAll(owner);
      // ADR-0047 §7: agent runs need a passkey, so their helpers and permissions end with the last one.
      helpers.endAll(owner);
      return method;
    });
  }

  /**
   * ADR-0033 §2: the code step of unlocking reveals in a browser session, after the caller proved the password. With
   * the second factor on, exactly one of a current authenticator code, an unused recovery code and a passkey from this
   * session (ADR-0034) is needed, and with Passkey required on, not a code; with it off, none may be sent.
   * {@code authorizationCheck} re-proves the session under the owner lock.
   */
  public Method proveForUnlock(UUID owner, String sessionDigest, Proof proof, Runnable authorizationCheck) {
    Objects.requireNonNull(sessionDigest, "sessionDigest");
    if (proof.count() > 1 || proof.code() != null && !Totp.wellFormed(proof.code()))
      throw new SecondFactorFailure(SECOND_FACTOR_INVALID_REQUEST);
    Optional<String> recovery = recovery(proof);
    return inOwnerTransaction(owner, authorizationCheck, account -> {
      if (!store.active(owner)) {
        if (proof.count() > 0)
          throw new SecondFactorFailure(SECOND_FACTOR_INVALID_REQUEST);
        return Method.NONE;
      }
      if (proof.count() == 0)
        throw new SecondFactorFailure(
          passkeys.required(owner) ? SECOND_FACTOR_PASSKEY_REQUIRED : SECOND_FACTOR_CODE_INVALID);
      SecondFactorStore.Factor factor = requireActive(owner);
      if (proof.recoveryCode() != null) {
        useRecoveryCode(owner, recovery.orElseThrow());
        return Method.RECOVERY_CODE;
      }
      return proveStepUp(factor, account, proof, sessionDigest, PasskeyStore.Purpose.UNLOCK);
    });
  }

  // ---- sign-in ---------------------------------------------------------------------------------------------------

  /** Whether the owner's sign-in needs a code. A pending setup never does. */
  @Transactional(propagation = Propagation.MANDATORY)
  public boolean requiredFor(UUID owner) {
    return store.active(owner);
  }

  /**
   * Issues a sign-in challenge after a correct password, inside the caller's owner-locked transaction. The database
   * keeps only the challenge's digest, the transport and a digest of the password hash it was issued against.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public IssuedChallenge issueChallenge(UUID owner, SessionTransport transport, String passwordHash) {
    Objects.requireNonNull(transport, "transport");
    Instant now = clock.instant();
    jdbc.update("DELETE FROM second_factor_challenges WHERE owner_id = ? AND expires_at <= ?", owner,
      OffsetDateTime.ofInstant(now, ZoneOffset.UTC));
    List<byte[]> live = jdbc.query(
      "SELECT challenge_digest FROM second_factor_challenges WHERE owner_id = ? " + "ORDER BY expires_at",
      (rs, row) -> rs.getBytes(1), owner);
    for (int i = 0; i <= live.size() - MAX_CHALLENGES_PER_OWNER; i++) {
      store.deleteChallenge(live.get(i));
      jdbc.update("DELETE FROM passkey_ceremonies WHERE owner_id = ? AND bound_to = ?", owner, live.get(i));
    }
    byte[] raw = new byte[CHALLENGE_BYTES];
    random.nextBytes(raw);
    try {
      String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
      Instant expires = now.plus(CHALLENGE_LIFETIME);
      byte[] digest = sha256(raw);
      store.insertChallenge(digest, owner, transport.name(), passwordDigest(passwordHash), CHALLENGE_ATTEMPTS, expires);
      // ADR-0034 §5: on the browser transport, an owner with passkeys is offered one for this same step. Its WebAuthn
      // challenge is bound to this sign-in challenge and ends with it. The bearer route never takes a passkey.
      if (transport != SessionTransport.BROWSER_COOKIE || !passkeys.usable(owner))
        return new IssuedChallenge(challenge, expires, null,
          transport == SessionTransport.BEARER ? false : passkeys.required(owner));
      return new IssuedChallenge(challenge, expires,
        passkeys.issueRequest(owner, PasskeyStore.Purpose.SIGN_IN, digest, passwordHash, expires),
        passkeys.required(owner));
    } finally {
      Arrays.fill(raw, (byte) 0);
    }
  }

  /** The digest that identifies a presented challenge; empty when it cannot be one. */
  public static Optional<byte[]> challengeDigest(String challenge) {
    if (challenge == null || challenge.length() != 43)
      return Optional.empty();
    byte[] raw;
    try {
      raw = Base64.getUrlDecoder().decode(challenge);
    } catch (IllegalArgumentException e) {
      return Optional.empty();
    }
    try {
      if (raw.length != CHALLENGE_BYTES
        || !Base64.getUrlEncoder().withoutPadding().encodeToString(raw).equals(challenge))
        return Optional.empty();
      return Optional.of(sha256(raw));
    } finally {
      Arrays.fill(raw, (byte) 0);
    }
  }

  /** The owner a challenge belongs to, read before the owner lock is taken. */
  @Transactional(readOnly = true, timeout = 10)
  public Optional<UUID> challengeOwner(byte[] digest) {
    return store.challengeOwner(digest);
  }

  /**
   * The code step of sign-in, inside the caller's transaction that holds the owner lock and has re-checked that the
   * account is eligible. Consumes the challenge on success; a wrong code spends one attempt and removes the challenge
   * after the last. Exactly one of the proof's three is set; a passkey only on the browser transport (ADR-0034 §2), and
   * with Passkey required on, an authenticator code is refused without being checked (not a guess, not counted).
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public Verdict verifyChallenge(byte[] digest, UserAccount owner, SessionTransport transport, Proof proof) {
    if (proof.count() != 1 || proof.passkey() != null && transport != SessionTransport.BROWSER_COOKIE)
      return Verdict.REFUSED;
    Optional<SecondFactorStore.Challenge> found = store.lockChallenge(digest);
    if (found.isEmpty())
      return Verdict.REFUSED;
    SecondFactorStore.Challenge challenge = found.orElseThrow();
    Instant now = clock.instant();
    if (!challenge.ownerId().equals(owner.getId()) || !challenge.expiresAt().isAfter(now)) {
      store.deleteChallenge(digest);
      return Verdict.REFUSED;
    }
    // A challenge finishes only on the transport that started it; the wrong route is not a guess, so it does not
    // count, and the challenge stays for its own route.
    if (!transport.name().equals(challenge.transport()))
      return Verdict.REFUSED;
    // A password change since the challenge was issued ends it: the password must be proven again.
    if (!MessageDigest.isEqual(challenge.passwordDigest(), passwordDigest(owner.getPasswordHash()))) {
      store.deleteChallenge(digest);
      return Verdict.REFUSED;
    }
    Optional<SecondFactorStore.Factor> factor = store.find(owner.getId()).filter(SecondFactorStore.Factor::active);
    if (factor.isEmpty()) {
      store.deleteChallenge(digest);
      return Verdict.REFUSED;
    }
    if (proof.code() != null && passkeys.required(owner.getId()))
      return Verdict.REFUSED;
    boolean right;
    Verdict accepted;
    if (proof.recoveryCode() != null) {
      Optional<String> normalized = RecoveryCodes.normalize(proof.recoveryCode());
      right = normalized.isPresent()
        && store.useRecoveryCode(owner.getId(), RecoveryCodes.digest(normalized.orElseThrow()), now);
      accepted = Verdict.ACCEPTED_RECOVERY;
    } else if (proof.passkey() != null) {
      right = passkeys.verify(owner.getId(), PasskeyStore.Purpose.SIGN_IN, digest, owner.getPasswordHash(),
        proof.passkey());
      accepted = Verdict.ACCEPTED_PASSKEY;
    } else {
      long step = match(factor.orElseThrow(), proof.code(), now);
      right = step >= 0 && store.acceptStep(owner.getId(), step);
      accepted = Verdict.ACCEPTED;
    }
    if (right) {
      store.deleteChallenge(digest);
      // ADR-0041 §5: a code or a passkey at sign-in, not a recovery code, opens the saved-key confirmation and the code
      // of the account steps again.
      if (accepted != Verdict.ACCEPTED_RECOVERY)
        store.clearWrongAnswers(owner.getId());
      return accepted;
    }
    if (challenge.attemptsLeft() <= 1)
      store.deleteChallenge(digest);
    else
      store.spendAttempt(digest);
    return Verdict.WRONG_CODE;
  }

  // ---- saved AI provider keys (ADR-0041 §5) ----------------------------------------------------------------------

  /**
   * Wrong answers after which the saved-key confirmation, making a run token, and the authenticator code of every account step (unlocking
   * reveals, adding a passkey, new recovery codes, turning two-step sign-in off), close for the owner in every session.
   */
  public static final int MAX_WRONG_ANSWERS = 5;

  /** What an answer to the saved-key confirmation came to. Only {@code WRONG} counts as a wrong answer. */
  public enum AiKeyVerdict {
    CODE, PASSKEY, WRONG,
    /** The code was right but a sign-in or another step already used it. */
    ALREADY_USED,
    /** Passkey required is on, so a code is not taken and was not checked. */
    PASSKEY_REQUIRED,
    /** Two-step sign-in is off. */
    NOT_ON;

    public boolean accepted() {
      return this == CODE || this == PASSKEY;
    }
  }

  /** Whether the owner has two-step sign-in on. */
  @Transactional(readOnly = true, timeout = 10)
  public boolean active(UUID owner) {
    return store.active(owner);
  }

  /**
   * Counts one answer before it is checked; {@link #releaseAiKeyAnswer} takes it back unless it was wrong. False when
   * the confirmation is closed or two-step sign-in is off.
   */
  @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 10)
  public boolean reserveAiKeyAnswer(UUID owner) {
    return store.reserveAnswer(owner, MAX_WRONG_ANSWERS);
  }

  @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 10)
  public void releaseAiKeyAnswer(UUID owner) {
    store.releaseAnswer(owner);
  }

  /**
   * Checks an authenticator code or a passkey made for this step, inside the transaction that then replaces the browser
   * session. A right answer clears the owner's wrong answers and ends the replaced session's open passkey challenges. A
   * wrong passkey spends its challenge, so the caller commits after {@code WRONG} too.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public AiKeyVerdict proveForAiKeys(UserAccount account, String sessionDigest, Proof proof, boolean saving) {
    AiKeyVerdict verdict = prove(account, sessionDigest, proof,
      saving ? PasskeyStore.Purpose.AI_KEY_SAVE : PasskeyStore.Purpose.AI_KEY_USE);
    if (verdict.accepted())
      passkeys.endSession(account.getId(), sessionDigest);
    return verdict;
  }

  /**
   * ADR-0043 §5: checks an authenticator code or a passkey made for this step, inside the transaction that then makes a
   * run token. The answers share the count of the saved-key confirmation and the account steps: a right one clears it. The session stays. A wrong
   * passkey spends its challenge, so the caller commits after {@code WRONG} too.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public AiKeyVerdict proveForRunToken(UserAccount account, String sessionDigest, Proof proof) {
    return prove(account, sessionDigest, proof, PasskeyStore.Purpose.RUN_TOKEN);
  }

  private AiKeyVerdict prove(UserAccount account, String sessionDigest, Proof proof, PasskeyStore.Purpose purpose) {
    if (proof.count() != 1 || proof.recoveryCode() != null)
      throw new IllegalArgumentException("one code or passkey");
    UUID owner = account.getId();
    Optional<SecondFactorStore.Factor> factor = store.find(owner).filter(SecondFactorStore.Factor::active);
    if (factor.isEmpty())
      return AiKeyVerdict.NOT_ON;
    AiKeyVerdict verdict;
    if (proof.passkey() != null) {
      if (!passkeys.verify(owner, purpose, PasskeyCeremonies.sessionBinding(sessionDigest), account.getPasswordHash(),
        proof.passkey()))
        return AiKeyVerdict.WRONG;
      verdict = AiKeyVerdict.PASSKEY;
    } else {
      if (passkeys.required(owner))
        return AiKeyVerdict.PASSKEY_REQUIRED;
      SecondFactorStore.Factor active = factor.orElseThrow();
      Instant now = clock.instant();
      long step = match(active, proof.code(), now);
      if (step < 0)
        return matchesAnyStep(active, proof.code(), now) ? AiKeyVerdict.ALREADY_USED : AiKeyVerdict.WRONG;
      if (!store.acceptStep(owner, step))
        return AiKeyVerdict.ALREADY_USED;
      verdict = AiKeyVerdict.CODE;
    }
    store.clearWrongAnswers(owner);
    return verdict;
  }

  // ---- approving an AI agent (ADR-0044 §4) -----------------------------------------------------------------------

  /** What the second step of an approval came to. Only {@code WRONG} counts as a wrong answer. */
  public enum AgentVerdict {
    /** Two-step sign-in is off, so the password alone was enough. */
    NOT_NEEDED, CODE, PASSKEY, WRONG,
    /** Two-step sign-in is on and neither a code nor a passkey was given. */
    MISSING,
    /** The code was right but a sign-in or another step already used it. */
    ALREADY_USED,
    /** Passkey required is on, so a code is not taken and was not checked. */
    PASSKEY_REQUIRED;

    public boolean accepted() {
      return this == NOT_NEEDED || this == CODE || this == PASSKEY;
    }
  }

  /** {@code approved} is what the approval stored, only when the verdict is accepted. */
  public record AgentProof<T>(AgentVerdict verdict, T approved) {
    @Override
    public String toString() {
      return "AgentProof[" + verdict + "]";
    }
  }

  /**
   * Under the owner's lock, checks a code or a passkey made for this step, if two-step sign-in is on, and runs {@code
   * approve} in the same transaction. The caller has proven the password; {@code authorizationCheck} checks that the
   * session and that password are still current. A recovery code is never taken. A wrong passkey spends its challenge.
   */
  public <T> AgentProof<T> proveForAgent(UUID owner, String sessionDigest, Proof proof, Runnable authorizationCheck,
    java.util.function.Supplier<T> approve) {
    if (proof.count() > 1 || proof.recoveryCode() != null || proof.code() != null && !Totp.wellFormed(proof.code()))
      throw new SecondFactorFailure(SECOND_FACTOR_INVALID_REQUEST);
    Objects.requireNonNull(sessionDigest, "sessionDigest");
    return inOwnerTransaction(owner, authorizationCheck, account -> {
      AgentVerdict verdict = agentVerdict(account, sessionDigest, proof);
      return new AgentProof<>(verdict, verdict.accepted() ? approve.get() : null);
    });
  }

  private AgentVerdict agentVerdict(UserAccount account, String sessionDigest, Proof proof) {
    UUID owner = account.getId();
    Optional<SecondFactorStore.Factor> factor = store.find(owner).filter(SecondFactorStore.Factor::active);
    if (factor.isEmpty())
      return AgentVerdict.NOT_NEEDED;
    if (proof.count() == 0)
      return AgentVerdict.MISSING;
    if (proof.passkey() != null)
      return passkeys.enabled() && passkeys.verify(owner, PasskeyStore.Purpose.AGENT_APPROVE,
        PasskeyCeremonies.sessionBinding(sessionDigest), account.getPasswordHash(), proof.passkey())
          ? AgentVerdict.PASSKEY
          : AgentVerdict.WRONG;
    if (passkeys.required(owner))
      return AgentVerdict.PASSKEY_REQUIRED;
    SecondFactorStore.Factor active = factor.orElseThrow();
    Instant now = clock.instant();
    long step = match(active, proof.code(), now);
    if (step < 0)
      return matchesAnyStep(active, proof.code(), now) ? AgentVerdict.ALREADY_USED : AgentVerdict.WRONG;
    return store.acceptStep(owner, step) ? AgentVerdict.CODE : AgentVerdict.ALREADY_USED;
  }

  // ---- the passkey steps of agent runs (ADR-0047 §4) -------------------------------------------------------------

  /** A step that takes a passkey and nothing else, with the person checked, for one exact content. */
  public enum ExactStep {
    START_HELPER(PasskeyStore.Purpose.AGENT_HELPER), ALLOW_TASK(PasskeyStore.Purpose.AGENT_TASK), LET_AGENT_ASK(
      PasskeyStore.Purpose.AGENT_ASK), APPROVE_RUN(PasskeyStore.Purpose.AGENT_RUN);

    private final PasskeyStore.Purpose purpose;

    ExactStep(PasskeyStore.Purpose purpose) {
      this.purpose = purpose;
    }
  }

  /** What an answer to such a step came to. Only {@code WRONG} counts as a wrong answer. */
  public enum ExactVerdict {
    CONFIRMED, WRONG,
    /** The right passkey, but the device didn't check the person. */
    PERSON_NOT_CHECKED,
    /** The step can't be taken now, which the caller knows from {@code content}; no challenge was spent. */
    NOT_NOW
  }

  /** {@code done} is what the step gave, only when it was confirmed. */
  public record ExactResult<T>(ExactVerdict verdict, T done) {
    @Override
    public String toString() {
      return "ExactResult[" + verdict + "]";
    }
  }

  /**
   * Passkey request options for one exact content, from a browser session. Under the owner's lock, {@code content} gives
   * the content's SHA-256 digest in hexadecimal, or {@code null} when the step can't be taken, which this returns too. No
   * password is asked for: the session was given it, and a second step (D49).
   */
  public java.util.Map<String, Object> askForExactly(UUID owner, String sessionDigest, ExactStep step,
    Runnable authorizationCheck, java.util.function.Supplier<String> content) {
    Objects.requireNonNull(sessionDigest, "sessionDigest");
    requirePasskeys();
    return inOwnerTransaction(owner, authorizationCheck, account -> {
      requireActive(owner);
      String digest = content.get();
      return digest == null
        ? null
        : passkeys.issueRequest(owner, step.purpose, PasskeyCeremonies.sessionBinding(sessionDigest),
          account.getPasswordHash(), clock.instant().plusMillis(PasskeyVerifier.TIMEOUT_MILLIS),
          HexFormat.of().parseHex(digest));
    });
  }

  /**
   * Under the owner's lock, checks a passkey's answer for exactly this content and runs {@code confirmed} in the same
   * transaction. A wrong passkey spends its challenge.
   */
  public <T> ExactResult<T> confirmExactly(UUID owner, String sessionDigest, ExactStep step, String passkey,
    Runnable authorizationCheck, java.util.function.Supplier<String> content,
    java.util.function.Supplier<T> confirmed) {
    Objects.requireNonNull(sessionDigest, "sessionDigest");
    requirePasskeys();
    return inOwnerTransaction(owner, authorizationCheck, account -> {
      requireActive(owner);
      String digest = content.get();
      if (digest == null)
        return new ExactResult<>(ExactVerdict.NOT_NOW, null);
      return switch (passkeys.verifyFor(owner, step.purpose, PasskeyCeremonies.sessionBinding(sessionDigest),
        account.getPasswordHash(), passkey, HexFormat.of().parseHex(digest))) {
        case RIGHT -> new ExactResult<>(ExactVerdict.CONFIRMED, confirmed.get());
        case WRONG -> new ExactResult<>(ExactVerdict.WRONG, null);
        case PERSON_NOT_CHECKED -> new ExactResult<>(ExactVerdict.PERSON_NOT_CHECKED, null);
      };
    });
  }

  private void requirePasskeys() {
    if (!passkeys.enabled())
      throw new SecondFactorFailure(PASSKEY_UNAVAILABLE);
  }

  /** ADR-0041 §5: ends the confirmations of all the owner's browser sessions, in the caller's transaction. */
  @Transactional(propagation = Propagation.MANDATORY)
  public void endAiKeyConfirmations(UUID owner) {
    store.endAiKeyConfirmations(owner);
  }

  /** Whether a refused code is right for the current time but for a step that was already used. */
  private boolean matchesAnyStep(SecondFactorStore.Factor factor, String code, Instant now) {
    byte[] secret = secrets.open(factor.ownerId(), factor.sealedSecret(), factor.rowVersion());
    try {
      return Totp.match(secret, code, Totp.step(now), null) >= 0;
    } finally {
      Arrays.fill(secret, (byte) 0);
    }
  }

  // ---- internals -------------------------------------------------------------------------------------------------

  <T> T inOwnerTransaction(UUID owner, Runnable authorizationCheck, Function<UserAccount, T> work) {
    var refused = new java.util.concurrent.atomic.AtomicReference<SecondFactorFailure>();
    try {
      T result = transaction.execute(status -> {
        UserAccount account = users.findForPolicyUpdate(owner)
          .orElseThrow(() -> new SecondFactorFailure(SECOND_FACTOR_SESSION_REQUIRED));
        em.refresh(account, LockModeType.PESSIMISTIC_WRITE);
        authorizationCheck.run();
        try {
          return work.apply(account);
        } catch (SecondFactorFailure failure) {
          if (!failure.keepsSpentChallenge())
            throw failure;
          // Commit the spent passkey challenge or the counted wrong code, then refuse.
          refused.set(failure);
          return null;
        }
      });
      if (refused.get() != null)
        throw refused.get();
      return result;
    } catch (SecondFactorFailure expected) {
      throw expected;
    } catch (RuntimeException unavailable) {
      // Never log the cause: it may name envelope or SQL details.
      throw new SecondFactorFailure(SECOND_FACTOR_FAILED);
    }
  }

  SecondFactorStore.Factor requireActive(UUID owner) {
    return store.find(owner).filter(SecondFactorStore.Factor::active)
      .orElseThrow(() -> new SecondFactorFailure(SECOND_FACTOR_NOT_ON));
  }

  /**
   * The step-up proof of an account route (ADR-0034 §1): a current authenticator code, refused while Passkey required
   * is on, or a passkey from this browser session for this step. Wrong codes are counted per account, together with the
   * wrong answers to the saved-key confirmation (ADR-0041 §5): after {@value #MAX_WRONG_ANSWERS}, no code is taken here
   * until a right passkey, or a sign-in with a code or a passkey. Someone who has the password and a session therefore
   * can't go on guessing codes from many addresses.
   */
  Method proveStepUp(SecondFactorStore.Factor factor, UserAccount account, Proof proof, String sessionDigest,
    PasskeyStore.Purpose purpose) {
    if (proof.passkey() != null) {
      if (sessionDigest == null || !passkeys.enabled())
        throw new SecondFactorFailure(SECOND_FACTOR_INVALID_REQUEST);
      if (!passkeys.verify(account.getId(), purpose, PasskeyCeremonies.sessionBinding(sessionDigest),
        account.getPasswordHash(), proof.passkey()))
        throw SecondFactorFailure.spent(PASSKEY_INVALID);
      store.clearWrongAnswers(account.getId());
      return Method.PASSKEY;
    }
    if (proof.code() == null)
      throw new SecondFactorFailure(SECOND_FACTOR_INVALID_REQUEST);
    if (passkeys.required(account.getId()))
      throw new SecondFactorFailure(SECOND_FACTOR_PASSKEY_REQUIRED);
    acceptCode(factor, proof.code());
    return Method.CODE;
  }

  void useRecoveryCode(UUID owner, String normalized) {
    if (!store.useRecoveryCode(owner, RecoveryCodes.digest(normalized), clock.instant()))
      throw new SecondFactorFailure(SECOND_FACTOR_CODE_INVALID);
  }

  private static Optional<String> recovery(Proof proof) {
    if (proof.recoveryCode() == null)
      return Optional.empty();
    Optional<String> normalized = RecoveryCodes.normalize(proof.recoveryCode());
    if (normalized.isEmpty())
      throw new SecondFactorFailure(SECOND_FACTOR_INVALID_REQUEST);
    return normalized;
  }

  /** The caller holds the owner lock, so answers sent at once are counted one after another. */
  private void acceptCode(SecondFactorStore.Factor factor, String code) {
    UUID owner = factor.ownerId();
    if (!store.reserveAnswer(owner, MAX_WRONG_ANSWERS))
      throw new SecondFactorFailure(SECOND_FACTOR_CODES_CLOSED);
    Instant now = clock.instant();
    long step = match(factor, code, now);
    if (step >= 0 && store.acceptStep(owner, step)) {
      store.clearWrongAnswers(owner);
      return;
    }
    // A right code that a sign-in or another step already used is not a guess.
    if (step >= 0 || matchesAnyStep(factor, code, now))
      throw new SecondFactorFailure(SECOND_FACTOR_CODE_INVALID);
    throw SecondFactorFailure.spent(SECOND_FACTOR_CODE_INVALID);
  }

  private long match(SecondFactorStore.Factor factor, String code, Instant now) {
    byte[] secret = secrets.open(factor.ownerId(), factor.sealedSecret(), factor.rowVersion());
    try {
      return Totp.match(secret, code, Totp.step(now), factor.lastStep());
    } finally {
      Arrays.fill(secret, (byte) 0);
    }
  }

  private List<String> replaceRecoveryCodes(UUID owner) {
    List<String> codes = RecoveryCodes.generate(random);
    List<byte[]> digests = new ArrayList<>(codes.size());
    for (String code : codes)
      digests.add(RecoveryCodes.digest(RecoveryCodes.normalize(code).orElseThrow()));
    store.replaceRecoveryCodes(owner, digests);
    return codes;
  }

  static String otpauthUri(String email, String secret) {
    String label = encode(ISSUER) + ":" + encode(email);
    return "otpauth://totp/" + label + "?secret=" + secret + "&issuer=" + encode(ISSUER) + "&algorithm=SHA1&digits="
      + Totp.DIGITS + "&period=" + Totp.STEP_SECONDS;
  }

  private static String encode(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
  }

  private static byte[] passwordDigest(String passwordHash) {
    return sha256(passwordHash.getBytes(StandardCharsets.UTF_8));
  }

  private static byte[] sha256(byte[] value) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(value);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable");
    }
  }
}
