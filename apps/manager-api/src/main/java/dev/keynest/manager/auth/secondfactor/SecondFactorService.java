package dev.keynest.manager.auth.secondfactor;

import dev.keynest.manager.auth.SessionTransport;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.auth.UserAccountRepository;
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

  /** What the status route says. Never the secret. */
  public record Status(boolean enabled, Instant enabledAt, int recoveryCodesLeft) {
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

  /** A sign-in challenge: the value goes to the client once; only its digest is stored. */
  public record IssuedChallenge(String challenge, Instant expiresAt) {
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

  SecondFactorService(SecondFactorStore store, SecondFactorSecrets secrets, UserAccountRepository users,
    EntityManager em, JdbcTemplate jdbc, Clock clock, PlatformTransactionManager transactions) {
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
    return factor.map(f -> new Status(true, f.confirmedAt(), store.unusedRecoveryCodes(owner)))
      .orElseGet(() -> new Status(false, null, 0));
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
      jdbc.update("DELETE FROM auth_sessions WHERE user_id = ? AND token_digest <> ?", owner, keepSessionDigest);
      return new RecoveryCodesIssued(codes);
    });
  }

  /** Replaces every recovery code; needs the password (checked by the caller) and a current authenticator code. */
  public RecoveryCodesIssued regenerateRecoveryCodes(UUID owner, String code, Runnable authorizationCheck) {
    if (!Totp.wellFormed(code))
      throw new SecondFactorFailure(SECOND_FACTOR_INVALID_REQUEST);
    return inOwnerTransaction(owner, authorizationCheck, account -> {
      SecondFactorStore.Factor factor = requireActive(owner);
      acceptCode(factor, code);
      return new RecoveryCodesIssued(replaceRecoveryCodes(owner));
    });
  }

  /**
   * Turns the second factor off and deletes the secret, the recovery codes and any challenge. Needs the password
   * (checked by the caller) and a current authenticator code or an unused recovery code. Sessions stay.
   */
  public void disable(UUID owner, String code, String recoveryCode, Runnable authorizationCheck) {
    if ((code == null) == (recoveryCode == null) || code != null && !Totp.wellFormed(code))
      throw new SecondFactorFailure(SECOND_FACTOR_INVALID_REQUEST);
    Optional<String> recovery = recoveryCode == null ? Optional.empty() : RecoveryCodes.normalize(recoveryCode);
    if (recoveryCode != null && recovery.isEmpty())
      throw new SecondFactorFailure(SECOND_FACTOR_INVALID_REQUEST);
    inOwnerTransaction(owner, authorizationCheck, account -> {
      SecondFactorStore.Factor factor = requireActive(owner);
      if (code != null)
        acceptCode(factor, code);
      else if (!store.useRecoveryCode(owner, RecoveryCodes.digest(recovery.orElseThrow()), clock.instant()))
        throw new SecondFactorFailure(SECOND_FACTOR_CODE_INVALID);
      store.deleteAll(owner);
      return null;
    });
  }

  /**
   * ADR-0033 §2: the code step of unlocking reveals in a browser session, after the caller proved the password. With
   * the second factor on, exactly one of a current authenticator code and an unused recovery code is needed; with it
   * off, none may be sent. {@code authorizationCheck} re-proves the session under the owner lock.
   */
  public void proveForUnlock(UUID owner, String code, String recoveryCode, Runnable authorizationCheck) {
    if (code != null && recoveryCode != null || code != null && !Totp.wellFormed(code))
      throw new SecondFactorFailure(SECOND_FACTOR_INVALID_REQUEST);
    Optional<String> recovery = recoveryCode == null ? Optional.empty() : RecoveryCodes.normalize(recoveryCode);
    if (recoveryCode != null && recovery.isEmpty())
      throw new SecondFactorFailure(SECOND_FACTOR_INVALID_REQUEST);
    inOwnerTransaction(owner, authorizationCheck, account -> {
      if (!store.active(owner)) {
        if (code != null || recoveryCode != null)
          throw new SecondFactorFailure(SECOND_FACTOR_INVALID_REQUEST);
        return null;
      }
      if (code == null && recoveryCode == null)
        throw new SecondFactorFailure(SECOND_FACTOR_CODE_INVALID);
      SecondFactorStore.Factor factor = requireActive(owner);
      if (code != null)
        acceptCode(factor, code);
      else if (!store.useRecoveryCode(owner, RecoveryCodes.digest(recovery.orElseThrow()), clock.instant()))
        throw new SecondFactorFailure(SECOND_FACTOR_CODE_INVALID);
      return null;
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
    for (int i = 0; i <= live.size() - MAX_CHALLENGES_PER_OWNER; i++)
      store.deleteChallenge(live.get(i));
    byte[] raw = new byte[CHALLENGE_BYTES];
    random.nextBytes(raw);
    try {
      String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
      Instant expires = now.plus(CHALLENGE_LIFETIME);
      store.insertChallenge(sha256(raw), owner, transport.name(), passwordDigest(passwordHash), CHALLENGE_ATTEMPTS,
        expires);
      return new IssuedChallenge(challenge, expires);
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
   * after the last. Exactly one of {@code code} and {@code recoveryCode} is set.
   */
  @Transactional(propagation = Propagation.MANDATORY)
  public Verdict verifyChallenge(byte[] digest, UserAccount owner, SessionTransport transport, String code,
    String recoveryCode) {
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
    boolean right;
    boolean recovery = recoveryCode != null;
    if (recovery) {
      Optional<String> normalized = RecoveryCodes.normalize(recoveryCode);
      right = normalized.isPresent()
        && store.useRecoveryCode(owner.getId(), RecoveryCodes.digest(normalized.orElseThrow()), now);
    } else {
      long step = match(factor.orElseThrow(), code, now);
      right = step >= 0 && store.acceptStep(owner.getId(), step);
    }
    if (right) {
      store.deleteChallenge(digest);
      return recovery ? Verdict.ACCEPTED_RECOVERY : Verdict.ACCEPTED;
    }
    if (challenge.attemptsLeft() <= 1)
      store.deleteChallenge(digest);
    else
      store.spendAttempt(digest);
    return Verdict.WRONG_CODE;
  }

  // ---- internals -------------------------------------------------------------------------------------------------

  private <T> T inOwnerTransaction(UUID owner, Runnable authorizationCheck, Function<UserAccount, T> work) {
    try {
      return transaction.execute(status -> {
        UserAccount account = users.findForPolicyUpdate(owner)
          .orElseThrow(() -> new SecondFactorFailure(SECOND_FACTOR_SESSION_REQUIRED));
        em.refresh(account, LockModeType.PESSIMISTIC_WRITE);
        authorizationCheck.run();
        return work.apply(account);
      });
    } catch (SecondFactorFailure expected) {
      throw expected;
    } catch (RuntimeException unavailable) {
      // Never log the cause: it may name envelope or SQL details.
      throw new SecondFactorFailure(SECOND_FACTOR_FAILED);
    }
  }

  private SecondFactorStore.Factor requireActive(UUID owner) {
    return store.find(owner).filter(SecondFactorStore.Factor::active)
      .orElseThrow(() -> new SecondFactorFailure(SECOND_FACTOR_NOT_ON));
  }

  private void acceptCode(SecondFactorStore.Factor factor, String code) {
    long step = match(factor, code, clock.instant());
    if (step < 0 || !store.acceptStep(factor.ownerId(), step))
      throw new SecondFactorFailure(SECOND_FACTOR_CODE_INVALID);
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
