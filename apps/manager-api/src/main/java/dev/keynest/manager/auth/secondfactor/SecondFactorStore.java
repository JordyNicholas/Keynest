package dev.keynest.manager.auth.secondfactor;

import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

/**
 * The three second-factor tables (ADR-0029 §4). Every statement names the owner, so a row never resolves for another
 * account. Callers run inside a transaction that already holds the owner lock, so these statements join it.
 */
@Component
final class SecondFactorStore {
  static final String PENDING = "pending";
  static final String ACTIVE = "active";

  /** One owner's row; {@code sealedSecret} is the Seal v2 envelope of the authenticator secret. */
  record Factor(UUID ownerId, String state, byte[] sealedSecret, long rowVersion, Long lastStep, Instant createdAt,
    Instant confirmedAt, Instant pendingExpiresAt) {
    boolean active() {
      return ACTIVE.equals(state);
    }

    @Override
    public String toString() {
      return "SecondFactor[redacted]";
    }
  }

  /** One challenge, read under its row lock. */
  record Challenge(UUID ownerId, String transport, byte[] passwordDigest, int attemptsLeft, Instant expiresAt) {
    @Override
    public String toString() {
      return "SecondFactorChallenge[redacted]";
    }
  }

  private static final RowMapper<Factor> FACTORS = (rs, row) -> new Factor(rs.getObject("owner_id", UUID.class),
    rs.getString("state"), rs.getBytes("sealed_secret"), rs.getLong("row_version"),
    rs.getObject("last_step") == null ? null : rs.getLong("last_step"),
    instant(rs.getObject("created_at", OffsetDateTime.class)),
    instant(rs.getObject("confirmed_at", OffsetDateTime.class)),
    instant(rs.getObject("pending_expires_at", OffsetDateTime.class)));
  private static final String FACTOR_COLUMNS = "owner_id, state, sealed_secret, row_version, last_step, created_at, "
    + "confirmed_at, pending_expires_at";

  private final JdbcTemplate jdbc;

  SecondFactorStore(JdbcTemplate jdbc) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
  }

  Optional<Factor> find(UUID owner) {
    return jdbc.query("SELECT " + FACTOR_COLUMNS + " FROM account_second_factor WHERE owner_id = ?", FACTORS, owner)
      .stream().findFirst();
  }

  /** Whether the owner has a confirmed second factor. */
  boolean active(UUID owner) {
    Long rows = jdbc.queryForObject("SELECT COUNT(*) FROM account_second_factor WHERE owner_id = ? AND state = ?",
      Long.class, owner, ACTIVE);
    return rows != null && rows > 0;
  }

  /** Replaces any pending row of the owner with a new pending secret. Never touches an active row. */
  void putPending(UUID owner, byte[] sealed, long rowVersion, Instant now, Instant expiresAt) {
    jdbc.update("DELETE FROM account_second_factor WHERE owner_id = ? AND state = ?", owner, PENDING);
    jdbc.update(
      "INSERT INTO account_second_factor (owner_id, state, sealed_secret, row_version, last_step, created_at, "
        + "confirmed_at, pending_expires_at) VALUES (?, ?, ?, ?, NULL, ?, NULL, ?)",
      owner, PENDING, sealed, rowVersion, at(now), at(expiresAt));
  }

  /** Turns the owner's pending row on, recording the step its confirming code used. */
  boolean activate(UUID owner, long rowVersion, long step, Instant now) {
    return jdbc.update(
      "UPDATE account_second_factor SET state = ?, last_step = ?, confirmed_at = ?, "
        + "pending_expires_at = NULL WHERE owner_id = ? AND state = ? AND row_version = ?",
      ACTIVE, step, at(now), owner, PENDING, rowVersion) == 1;
  }

  /** Records an accepted step; refused when another request accepted this or a later step first. */
  boolean acceptStep(UUID owner, long step) {
    return jdbc.update("UPDATE account_second_factor SET last_step = ? WHERE owner_id = ? AND state = ? AND "
      + "(last_step IS NULL OR last_step < ?)", step, owner, ACTIVE, step) == 1;
  }

  /** Replaces the sealed secret after a key change; refused when the row changed meanwhile. */
  boolean reseal(UUID owner, long fromVersion, byte[] sealed, long toVersion) {
    return jdbc.update(
      "UPDATE account_second_factor SET sealed_secret = ?, row_version = ? WHERE owner_id = ? AND " + "row_version = ?",
      sealed, toVersion, owner, fromVersion) == 1;
  }

  /**
   * Deletes the owner's secret, recovery codes, challenges, passkeys and passkey challenges (ADR-0034 §1), and their
   * saved AI provider keys and confirmations, which need two-step sign-in (ADR-0041 §4).
   */
  void deleteAll(UUID owner) {
    endAiKeyConfirmations(owner);
    jdbc.update("DELETE FROM account_ai_keys WHERE owner_id = ?", owner);
    jdbc.update("DELETE FROM passkey_ceremonies WHERE owner_id = ?", owner);
    jdbc.update("DELETE FROM account_passkeys WHERE owner_id = ?", owner);
    jdbc.update("DELETE FROM second_factor_challenges WHERE owner_id = ?", owner);
    jdbc.update("DELETE FROM account_recovery_codes WHERE owner_id = ?", owner);
    jdbc.update("DELETE FROM account_second_factor WHERE owner_id = ?", owner);
  }

  // ---- the confirmation for saved AI provider keys (ADR-0041 §5) ---------------------------------------------------

  /** Ends the confirmations of all the owner's browser sessions. */
  void endAiKeyConfirmations(UUID owner) {
    jdbc.update("DELETE FROM browser_session_ai_confirmations WHERE owner_id = ?", owner);
  }

  // The column's name is older than its second use: the account steps' wrong codes are counted in it too.

  /**
   * Counts an answer as wrong before it is checked, so answers sent at once cannot get past the limit. False when the
   * owner has no active second factor or {@code limit} wrong answers already.
   */
  boolean reserveAnswer(UUID owner, int limit) {
    return jdbc.update("UPDATE account_second_factor SET ai_key_wrong_answers = ai_key_wrong_answers + 1 "
      + "WHERE owner_id = ? AND state = ? AND ai_key_wrong_answers < ?", owner, ACTIVE, limit) == 1;
  }

  /** Takes back a counted answer that turned out not to be a wrong one. */
  void releaseAnswer(UUID owner) {
    jdbc.update("UPDATE account_second_factor SET ai_key_wrong_answers = ai_key_wrong_answers - 1 "
      + "WHERE owner_id = ? AND ai_key_wrong_answers > 0", owner);
  }

  /** A right code or passkey opens the confirmation and the account steps again. */
  void clearWrongAnswers(UUID owner) {
    jdbc.update(
      "UPDATE account_second_factor SET ai_key_wrong_answers = 0 WHERE owner_id = ? AND ai_key_wrong_answers > 0",
      owner);
  }

  void replaceRecoveryCodes(UUID owner, List<byte[]> digests) {
    jdbc.update("DELETE FROM account_recovery_codes WHERE owner_id = ?", owner);
    for (byte[] digest : digests)
      jdbc.update("INSERT INTO account_recovery_codes (owner_id, code_digest, used_at) VALUES (?, ?, NULL)", owner,
        digest);
  }

  /**
   * Marks the unused recovery code with {@code digest} as used. Every unused digest of the owner is compared in
   * constant time, so the time taken does not say how close a guess came.
   */
  boolean useRecoveryCode(UUID owner, byte[] digest, Instant now) {
    List<byte[]> unused = jdbc.query(
      "SELECT code_digest FROM account_recovery_codes WHERE owner_id = ? AND " + "used_at IS NULL",
      (rs, row) -> rs.getBytes(1), owner);
    byte[] found = null;
    for (byte[] candidate : unused)
      if (MessageDigest.isEqual(candidate, digest) && found == null)
        found = candidate;
    return found != null && jdbc.update(
      "UPDATE account_recovery_codes SET used_at = ? WHERE owner_id = ? AND " + "code_digest = ? AND used_at IS NULL",
      at(now), owner, found) == 1;
  }

  int unusedRecoveryCodes(UUID owner) {
    Integer rows = jdbc.queryForObject(
      "SELECT COUNT(*) FROM account_recovery_codes WHERE owner_id = ? AND " + "used_at IS NULL", Integer.class, owner);
    return rows == null ? 0 : rows;
  }

  void insertChallenge(byte[] digest, UUID owner, String transport, byte[] passwordDigest, int attempts,
    Instant expiresAt) {
    jdbc.update(
      "INSERT INTO second_factor_challenges (challenge_digest, owner_id, transport, password_digest, "
        + "attempts_left, expires_at) VALUES (?, ?, ?, ?, ?, ?)",
      digest, owner, transport, passwordDigest, attempts, at(expiresAt));
  }

  /** The owner of a challenge, read without a lock, to take the owner lock before the challenge's own. */
  Optional<UUID> challengeOwner(byte[] digest) {
    return jdbc.query("SELECT owner_id FROM second_factor_challenges WHERE challenge_digest = ?",
      (rs, row) -> rs.getObject(1, UUID.class), digest).stream().findFirst();
  }

  Optional<Challenge> lockChallenge(byte[] digest) {
    return jdbc.query(
      "SELECT owner_id, transport, password_digest, attempts_left, expires_at FROM "
        + "second_factor_challenges WHERE challenge_digest = ? FOR UPDATE",
      (rs, row) -> new Challenge(rs.getObject(1, UUID.class), rs.getString(2), rs.getBytes(3), rs.getInt(4),
        instant(rs.getObject(5, OffsetDateTime.class))),
      digest).stream().findFirst();
  }

  void spendAttempt(byte[] digest) {
    jdbc.update("UPDATE second_factor_challenges SET attempts_left = attempts_left - 1 WHERE challenge_digest = ? "
      + "AND attempts_left > 1", digest);
  }

  void deleteChallenge(byte[] digest) {
    jdbc.update("DELETE FROM second_factor_challenges WHERE challenge_digest = ?", digest);
  }

  /** Removes expired challenges and pending setups; returns how many rows went. */
  int removeExpired(Instant now) {
    return jdbc.update("DELETE FROM second_factor_challenges WHERE expires_at <= ?", at(now))
      + jdbc.update("DELETE FROM account_second_factor WHERE state = ? AND pending_expires_at <= ?", PENDING, at(now));
  }

  /** Up to {@code limit} owners, in ID order, whose secret does not name a per-user data key. */
  List<UUID> ownersNotOnDataKey(int limit) {
    List<UUID> owners = new ArrayList<>();
    jdbc.query("SELECT owner_id, sealed_secret FROM account_second_factor ORDER BY owner_id", rs -> {
      if (owners.size() < limit && SecondFactorSecrets.dataKeyIdOf(rs.getBytes(2)).isEmpty())
        owners.add(rs.getObject(1, UUID.class));
    });
    return owners;
  }

  /** Every stored sealed secret, for the keyring's bookkeeping; one row per account. */
  List<byte[]> sealedSecrets() {
    return jdbc.query("SELECT sealed_secret FROM account_second_factor", (rs, row) -> rs.getBytes(1));
  }

  private static OffsetDateTime at(Instant instant) {
    return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
  }

  private static Instant instant(OffsetDateTime value) {
    return value == null ? null : value.toInstant();
  }
}
