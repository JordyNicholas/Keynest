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
    return jdbc.update(
      "UPDATE user_data_keys SET encryption_count = encryption_count + 1, updated_at = ? "
        + "WHERE active_user_id = ? AND data_key_id = ?",
      OffsetDateTime.ofInstant(now, ZoneOffset.UTC), userId, dataKeyId) == 1;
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

  long count() {
    Long rows = jdbc.queryForObject("SELECT COUNT(*) FROM user_data_keys", Long.class);
    return rows == null ? 0 : rows;
  }

  private static Optional<Row> first(List<Row> rows) {
    return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
  }
}
