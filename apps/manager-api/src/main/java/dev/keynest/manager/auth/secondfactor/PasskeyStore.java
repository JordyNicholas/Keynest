package dev.keynest.manager.auth.secondfactor;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

/**
 * The passkey tables (ADR-0034 §6). Every statement names the owner, so a row never resolves for another account.
 * Callers run inside a transaction that already holds the owner lock, so these statements join it.
 */
@Component
final class PasskeyStore {
  /** The step a WebAuthn challenge was issued for (ADR-0034 §5); a challenge works only for its own. */
  enum Purpose {
    REGISTER, SIGN_IN, UNLOCK, ADD, REQUIRED, RECOVERY_CODES, DISABLE,
    /** ADR-0041 §5: confirming a browser session to save, or to use, a saved AI provider key. */
    AI_KEY_SAVE, AI_KEY_USE,
    /** ADR-0043 §5: making a run token. */
    RUN_TOKEN,
    /** ADR-0044 §4: approving an AI agent. */
    AGENT_APPROVE,
    /** ADR-0047 §4: starting a helper, allowing a task, letting an agent ask, and approving a run; each for one exact content. */
    AGENT_HELPER, AGENT_TASK, AGENT_ASK, AGENT_RUN
  }

  /** One stored passkey. The public key is the COSE key; nothing here is secret. */
  record Passkey(UUID id, UUID ownerId, byte[] credentialId, byte[] publicKey, int algorithm, long signCount,
    String transports, byte[] aaguid, boolean backupEligible, boolean backedUp, boolean uvInitialized, String name,
    Instant createdAt, Instant lastUsedAt) {
    @Override
    public String toString() {
      return "Passkey[" + id + "]";
    }
  }

  /** One ceremony, read under its row lock. */
  record Ceremony(UUID ownerId, Purpose purpose, byte[] boundTo, byte[] passwordDigest, Instant expiresAt,
    byte[] contentDigest) {
    @Override
    public String toString() {
      return "PasskeyCeremony[" + purpose + "]";
    }
  }

  private static final String COLUMNS = "id, owner_id, credential_id, public_key, algorithm, sign_count, transports, "
    + "aaguid, backup_eligible, backed_up, uv_initialized, name, created_at, last_used_at";
  private static final RowMapper<Passkey> PASSKEYS = (rs, row) -> new Passkey(rs.getObject("id", UUID.class),
    rs.getObject("owner_id", UUID.class), rs.getBytes("credential_id"), rs.getBytes("public_key"),
    rs.getInt("algorithm"), rs.getLong("sign_count"), rs.getString("transports"), rs.getBytes("aaguid"),
    rs.getBoolean("backup_eligible"), rs.getBoolean("backed_up"), rs.getBoolean("uv_initialized"), rs.getString("name"),
    instant(rs.getObject("created_at", OffsetDateTime.class)),
    instant(rs.getObject("last_used_at", OffsetDateTime.class)));

  /**
   * Only passkeys added since two-step sign-in was last turned on count (ADR-0034 §9). Turning it on deletes earlier
   * ones, but a release from before passkeys doesn't know about them, so it can leave some behind.
   */
  private static final String CURRENT = " AND EXISTS (SELECT 1 FROM account_second_factor f "
    + "WHERE f.owner_id = account_passkeys.owner_id AND f.state = '" + SecondFactorStore.ACTIVE
    + "' AND f.confirmed_at <= account_passkeys.created_at)";

  private final JdbcTemplate jdbc;

  PasskeyStore(JdbcTemplate jdbc) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
  }

  // ---- passkeys ----------------------------------------------------------------------------------------------------

  /** The owner's passkeys, oldest first. */
  List<Passkey> list(UUID owner) {
    return jdbc.query(
      "SELECT " + COLUMNS + " FROM account_passkeys WHERE owner_id = ?" + CURRENT + " ORDER BY created_at, id",
      PASSKEYS, owner);
  }

  int count(UUID owner) {
    Integer rows = jdbc.queryForObject("SELECT COUNT(*) FROM account_passkeys WHERE owner_id = ?" + CURRENT,
      Integer.class, owner);
    return rows == null ? 0 : rows;
  }

  Optional<Passkey> find(UUID owner, UUID id) {
    return jdbc.query("SELECT " + COLUMNS + " FROM account_passkeys WHERE owner_id = ? AND id = ?" + CURRENT, PASSKEYS,
      owner, id).stream().findFirst();
  }

  /** The owner's passkey with this credential ID; another owner's is never found. */
  Optional<Passkey> findByCredential(UUID owner, byte[] credentialId) {
    return jdbc.query("SELECT " + COLUMNS + " FROM account_passkeys WHERE owner_id = ? AND credential_id = ?" + CURRENT,
      PASSKEYS, owner, credentialId).stream().findFirst();
  }

  /** Whether any account already holds this credential ID. */
  boolean credentialTaken(byte[] credentialId) {
    Integer rows = jdbc.queryForObject("SELECT COUNT(*) FROM account_passkeys WHERE credential_id = ?", Integer.class,
      credentialId);
    return rows != null && rows > 0;
  }

  void insert(Passkey passkey) {
    jdbc.update("INSERT INTO account_passkeys (" + COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
      passkey.id(), passkey.ownerId(), passkey.credentialId(), passkey.publicKey(), passkey.algorithm(),
      passkey.signCount(), passkey.transports(), passkey.aaguid(), passkey.backupEligible(), passkey.backedUp(),
      passkey.uvInitialized(), passkey.name(), at(passkey.createdAt()), null);
  }

  /** Records a use: the new counter (never lower, checked by the caller), the backed-up flag and the time. */
  boolean recordUse(UUID owner, UUID id, long signCount, boolean backedUp, boolean uvInitialized, Instant now) {
    return jdbc.update(
      "UPDATE account_passkeys SET sign_count = ?, backed_up = ?, uv_initialized = ?, last_used_at = ? "
        + "WHERE owner_id = ? AND id = ? AND sign_count <= ?",
      signCount, backedUp, uvInitialized, at(now), owner, id, signCount) == 1;
  }

  boolean rename(UUID owner, UUID id, String name) {
    return jdbc.update("UPDATE account_passkeys SET name = ? WHERE owner_id = ? AND id = ?", name, owner, id) == 1;
  }

  boolean delete(UUID owner, UUID id) {
    return jdbc.update("DELETE FROM account_passkeys WHERE owner_id = ? AND id = ?", owner, id) == 1;
  }

  /** Deletes the owner's passkeys and ceremonies; the switch goes with the second-factor row. */
  void deleteAll(UUID owner) {
    jdbc.update("DELETE FROM passkey_ceremonies WHERE owner_id = ?", owner);
    jdbc.update("DELETE FROM account_passkeys WHERE owner_id = ?", owner);
  }

  // ---- the switch and the user handle ------------------------------------------------------------------------------

  /** Whether the owner's active second factor has Passkey required on. */
  boolean required(UUID owner) {
    List<Boolean> rows = jdbc.query(
      "SELECT passkey_required FROM account_second_factor WHERE owner_id = ? AND state = ?",
      (rs, row) -> rs.getBoolean(1), owner, SecondFactorStore.ACTIVE);
    return !rows.isEmpty() && rows.getFirst();
  }

  boolean setRequired(UUID owner, boolean required) {
    return jdbc.update("UPDATE account_second_factor SET passkey_required = ? WHERE owner_id = ? AND state = ?",
      required, owner, SecondFactorStore.ACTIVE) == 1;
  }

  /** How many accounts have the switch on; logged at startup when passkeys are off on this installation. */
  long requiredAccounts() {
    Long rows = jdbc.queryForObject("SELECT COUNT(*) FROM account_second_factor WHERE passkey_required = TRUE",
      Long.class);
    return rows == null ? 0 : rows;
  }

  Optional<byte[]> userHandle(UUID owner) {
    return jdbc
      .query("SELECT user_handle FROM account_passkey_handles WHERE owner_id = ?", (rs, row) -> rs.getBytes(1), owner)
      .stream().findFirst();
  }

  void insertUserHandle(UUID owner, byte[] handle) {
    jdbc.update("INSERT INTO account_passkey_handles (owner_id, user_handle) VALUES (?, ?)", owner, handle);
  }

  // ---- ceremonies --------------------------------------------------------------------------------------------------

  /** {@code contentDigest} is {@code null} for a step that is only named, and never for one made for an exact content. */
  void insertCeremony(byte[] digest, UUID owner, Purpose purpose, byte[] boundTo, byte[] passwordDigest,
    Instant expiresAt, byte[] contentDigest) {
    jdbc.update(
      "INSERT INTO passkey_ceremonies (challenge_digest, owner_id, purpose, bound_to, password_digest, expires_at, "
        + "content_digest) VALUES (?, ?, ?, ?, ?, ?, ?)",
      digest, owner, purpose.name(), boundTo, passwordDigest, at(expiresAt), contentDigest);
  }

  /** The owner's ceremony with this digest, locked; another owner's is never found. */
  Optional<Ceremony> lockCeremony(UUID owner, byte[] digest) {
    return jdbc
      .query(
        "SELECT owner_id, purpose, bound_to, password_digest, expires_at, content_digest FROM passkey_ceremonies "
          + "WHERE challenge_digest = ? AND owner_id = ? FOR UPDATE",
        (rs, row) -> new Ceremony(rs.getObject(1, UUID.class), Purpose.valueOf(rs.getString(2)), rs.getBytes(3),
          rs.getBytes(4), instant(rs.getObject(5, OffsetDateTime.class)), rs.getBytes(6)),
        digest, owner)
      .stream().findFirst();
  }

  void deleteCeremony(byte[] digest) {
    jdbc.update("DELETE FROM passkey_ceremonies WHERE challenge_digest = ?", digest);
  }

  /** Removes every challenge bound to one sign-in or browser session. */
  void deleteCeremonies(UUID owner, byte[] boundTo) {
    jdbc.update("DELETE FROM passkey_ceremonies WHERE owner_id = ? AND bound_to = ?", owner, boundTo);
  }

  /** Removes the owner's earlier ceremonies for the same step and binding, so one is live at a time. */
  void deleteCeremonies(UUID owner, Purpose purpose, byte[] boundTo) {
    jdbc.update("DELETE FROM passkey_ceremonies WHERE owner_id = ? AND purpose = ? AND bound_to = ?", owner,
      purpose.name(), boundTo);
  }

  /**
   * Removes expired ceremonies, and passkeys that don't count: their owner has no active second factor, or turned it on
   * again after they were added (ADR-0034 §9: left behind by a previous release). Returns how many rows went.
   */
  int removeExpired(Instant now) {
    return jdbc.update("DELETE FROM passkey_ceremonies WHERE expires_at <= ?", at(now)) + jdbc.update(
      "DELETE FROM account_passkeys WHERE NOT EXISTS (SELECT 1 FROM account_second_factor f "
        + "WHERE f.owner_id = account_passkeys.owner_id AND f.state = ? AND f.confirmed_at <= account_passkeys.created_at)",
      SecondFactorStore.ACTIVE);
  }

  private static OffsetDateTime at(Instant instant) {
    return instant == null ? null : OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
  }

  private static Instant instant(OffsetDateTime value) {
    return value == null ? null : value.toInstant();
  }
}
