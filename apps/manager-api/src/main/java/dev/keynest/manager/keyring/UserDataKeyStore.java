package dev.keynest.manager.keyring;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * The {@code user_data_keys} table (ADR-0026 §1). Callers run inside the vault write transaction, under the owner lock,
 * so the JDBC statements here join that transaction. Lookups always name the user, so a data key ID never resolves to
 * another user's row.
 */
final class UserDataKeyStore {

  static final String ACTIVE = "active";
  static final String RETIRING = "retiring";

  /** One stored data key; {@code wrappedKey} is the Seal v2 envelope under the master key. */
  record Row(UUID userId, String dataKeyId, byte[] wrappedKey, String masterKeyId, String state, long encryptions) {
  }

  private static final RowMapper<Row> ROWS = (rs, rowNumber) -> new Row(rs.getObject("user_id", UUID.class),
    rs.getString("data_key_id"), rs.getBytes("wrapped_key"), rs.getString("master_key_id"), rs.getString("state"),
    rs.getLong("encryption_count"));
  private static final String COLUMNS = "user_id, data_key_id, wrapped_key, master_key_id, state, encryption_count";

  private final JdbcTemplate jdbc;

  UserDataKeyStore(JdbcTemplate jdbc) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
  }

  Optional<Row> find(UUID userId, String dataKeyId) {
    return first(jdbc.query("SELECT " + COLUMNS + " FROM user_data_keys WHERE user_id = ? AND data_key_id = ?", ROWS,
      userId, dataKeyId));
  }

  Optional<Row> findActive(UUID userId) {
    return first(jdbc.query("SELECT " + COLUMNS + " FROM user_data_keys WHERE active_user_id = ?", ROWS, userId));
  }

  void insertActive(UUID userId, String dataKeyId, byte[] wrappedKey, String masterKeyId, Instant now) {
    OffsetDateTime at = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
    jdbc.update(
      "INSERT INTO user_data_keys (data_key_id, user_id, wrapped_key, master_key_id, state, active_user_id, "
        + "encryption_count, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?)",
      dataKeyId, userId, wrappedKey, masterKeyId, ACTIVE, userId, at, at);
  }

  /** Counts one encryption with the user's active key. False when that key is no longer the active one. */
  boolean countEncryption(UUID userId, String dataKeyId, Instant now) {
    return countEncryption(userId, dataKeyId, now, 1);
  }

  /** Counts {@code encryptions} seals under the user's active key; false when it is no longer the active key. */
  boolean countEncryption(UUID userId, String dataKeyId, Instant now, int encryptions) {
    return jdbc.update(
      "UPDATE user_data_keys SET encryption_count = encryption_count + ?, updated_at = ? "
        + "WHERE active_user_id = ? AND data_key_id = ?",
      encryptions, OffsetDateTime.ofInstant(now, ZoneOffset.UTC), userId, dataKeyId) == 1;
  }

  /** Moves the user's active key to {@code retiring}, which frees the active slot for the next key. */
  void retire(UUID userId, String dataKeyId, Instant now) {
    int changed = jdbc.update(
      "UPDATE user_data_keys SET state = ?, active_user_id = NULL, updated_at = ? "
        + "WHERE active_user_id = ? AND data_key_id = ?",
      RETIRING, OffsetDateTime.ofInstant(now, ZoneOffset.UTC), userId, dataKeyId);
    if (changed != 1)
      throw new IllegalStateException("data key refused: the active data key changed during this write");
  }

  /** The number of active data keys in {@code scope}: every user, or one user ID (ADR-0026 §3). */
  long countActive(String scope) {
    Long rows = KeyringCodes.ALL.equals(scope)
      ? jdbc.queryForObject("SELECT COUNT(*) FROM user_data_keys WHERE state = ?", Long.class, ACTIVE)
      : jdbc.queryForObject("SELECT COUNT(*) FROM user_data_keys WHERE active_user_id = ?", Long.class,
        UUID.fromString(scope));
    return rows == null ? 0 : rows;
  }

  /**
   * Moves every active data key in {@code scope} to {@code retiring} (ADR-0026 §3, data key rotation by code). The next
   * write of each user creates a new active key; the background reseal moves the user's items to it.
   */
  int retireActive(String scope, Instant now) {
    OffsetDateTime at = OffsetDateTime.ofInstant(now, ZoneOffset.UTC);
    return KeyringCodes.ALL.equals(scope)
      ? jdbc.update("UPDATE user_data_keys SET state = ?, active_user_id = NULL, updated_at = ? WHERE state = ?",
        RETIRING, at, ACTIVE)
      : jdbc.update(
        "UPDATE user_data_keys SET state = ?, active_user_id = NULL, updated_at = ? " + "WHERE active_user_id = ?",
        RETIRING, at, UUID.fromString(scope));
  }

  /** ADR-0041 §3: deletes every saved AI provider key, for the compromise procedure; returns how many there were. */
  int deleteSavedAiKeys() {
    return jdbc.update("DELETE FROM account_ai_keys");
  }

  /** ADR-0043 §5: deletes every run token, for the compromise procedure; returns how many there were. */
  int deleteRunTokens() {
    return jdbc.update("DELETE FROM run_tokens");
  }

  /**
   * ADR-0047 §7: deletes every agent run helper, with its session and tasks, every permission to ask and every open
   * run, for the compromise procedure; returns how many helpers there were.
   */
  int deleteAgentHelpers() {
    jdbc.update("DELETE FROM agent_ask_permissions");
    jdbc.update("DELETE FROM agent_runs WHERE ended_at IS NULL");
    return jdbc.update("DELETE FROM agent_helpers");
  }

  /** Users with at least one retiring data key, in ID order after {@code after} ({@code null} for the first page). */
  List<UUID> usersWithRetiringKeys(UUID after, int limit) {
    return after == null
      ? jdbc.queryForList("SELECT DISTINCT user_id FROM user_data_keys WHERE state = ? ORDER BY user_id LIMIT ?",
        UUID.class, RETIRING, limit)
      : jdbc.queryForList(
        "SELECT DISTINCT user_id FROM user_data_keys WHERE state = ? AND user_id > ? ORDER BY user_id LIMIT ?",
        UUID.class, RETIRING, after, limit);
  }

  /** The IDs of {@code userId}'s retiring data keys. */
  List<String> retiringKeyIds(UUID userId) {
    return jdbc.queryForList(
      "SELECT data_key_id FROM user_data_keys WHERE user_id = ? AND state = ? ORDER BY data_key_id", String.class,
      userId, RETIRING);
  }

  /** Deletes one of {@code userId}'s retiring data keys; an active key is never deleted here. */
  boolean deleteRetiring(UUID userId, String dataKeyId) {
    return jdbc.update("DELETE FROM user_data_keys WHERE user_id = ? AND data_key_id = ? AND state = ?", userId,
      dataKeyId, RETIRING) == 1;
  }

  long count() {
    Long rows = jdbc.queryForObject("SELECT COUNT(*) FROM user_data_keys", Long.class);
    return rows == null ? 0 : rows;
  }

  private static Optional<Row> first(List<Row> rows) {
    return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
  }
}
