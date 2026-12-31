package dev.keynest.manager.ai;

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

/** The {@code account_ai_keys} table (ADR-0041 §3). Every read for an owner names that owner. */
@Component
final class SavedAiKeyStore {
  /** One saved key; {@code sealedKey} is its Seal v2 envelope. */
  record Row(UUID ownerId, String providerId, UUID keyId, byte[] sealedKey, long rowVersion, Instant savedAt,
    Instant lastUsedAt, Instant refusedAt) {
    @Override
    public String toString() {
      return "SavedAiKey[redacted]";
    }
  }

  private static final String COLUMNS = "k.owner_id, k.provider_id, k.key_id, k.sealed_key, k.row_version, k.saved_at, "
    + "k.last_used_at, k.refused_at";
  /** Only a key saved under the second factor that is still active (ADR-0041 §4). */
  private static final String USABLE = " FROM account_ai_keys k JOIN account_second_factor f ON f.owner_id = k.owner_id "
    + "AND f.state = 'active' AND f.confirmed_at = k.second_factor_confirmed_at WHERE k.owner_id = ?";
  private static final RowMapper<Row> ROWS = (rs, index) -> new Row(rs.getObject(1, UUID.class), rs.getString(2),
    rs.getObject(3, UUID.class), rs.getBytes(4), rs.getLong(5), instant(rs.getObject(6, OffsetDateTime.class)),
    instant(rs.getObject(7, OffsetDateTime.class)), instant(rs.getObject(8, OffsetDateTime.class)));

  private final JdbcTemplate jdbc;

  SavedAiKeyStore(JdbcTemplate jdbc) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
  }

  /** The owner's keys that can be used, by provider. */
  List<Row> usable(UUID owner) {
    return jdbc.query("SELECT " + COLUMNS + USABLE + " ORDER BY k.provider_id", ROWS, owner);
  }

  Optional<Row> usable(UUID owner, String providerId) {
    return jdbc.query("SELECT " + COLUMNS + USABLE + " AND k.provider_id = ?", ROWS, owner, providerId).stream()
      .findFirst();
  }

  /** Every row of the owner, for the keyring's bookkeeping. */
  List<Row> all(UUID owner) {
    return jdbc.query("SELECT " + COLUMNS + " FROM account_ai_keys k WHERE k.owner_id = ? ORDER BY k.provider_id", ROWS,
      owner);
  }

  Optional<Row> find(UUID owner, String providerId) {
    return jdbc.query("SELECT " + COLUMNS + " FROM account_ai_keys k WHERE k.owner_id = ? AND k.provider_id = ?", ROWS,
      owner, providerId).stream().findFirst();
  }

  /** When the owner's active second factor was confirmed; empty when two-step sign-in is off. */
  Optional<OffsetDateTime> secondFactor(UUID owner) {
    return jdbc.query("SELECT confirmed_at FROM account_second_factor WHERE owner_id = ? AND state = 'active'",
      (rs, index) -> rs.getObject(1, OffsetDateTime.class), owner).stream().findFirst();
  }

  /** Saves the owner's key for a provider in place of any earlier one. */
  void replace(UUID owner, String providerId, UUID keyId, byte[] sealed, long rowVersion, OffsetDateTime secondFactor,
    Instant now) {
    jdbc.update("DELETE FROM account_ai_keys WHERE owner_id = ? AND provider_id = ?", owner, providerId);
    jdbc.update(
      "INSERT INTO account_ai_keys (owner_id, provider_id, key_id, sealed_key, row_version, "
        + "second_factor_confirmed_at, saved_at, last_used_at, refused_at) VALUES (?, ?, ?, ?, ?, ?, ?, NULL, NULL)",
      owner, providerId, keyId, sealed, rowVersion, secondFactor, at(now));
  }

  boolean delete(UUID owner, String providerId) {
    return jdbc.update("DELETE FROM account_ai_keys WHERE owner_id = ? AND provider_id = ?", owner, providerId) == 1;
  }

  /** Deletes exactly this version of a row. */
  boolean delete(Row row) {
    return jdbc.update(
      "DELETE FROM account_ai_keys WHERE owner_id = ? AND provider_id = ? AND key_id = ? AND row_version = ?",
      row.ownerId(), row.providerId(), row.keyId(), row.rowVersion()) == 1;
  }

  /** Replaces the sealed key after a data key change; refused when the row changed meanwhile. */
  boolean reseal(Row row, byte[] sealed, long rowVersion) {
    return jdbc.update(
      "UPDATE account_ai_keys SET sealed_key = ?, row_version = ? WHERE owner_id = ? AND provider_id = ? AND "
        + "key_id = ? AND row_version = ?",
      sealed, rowVersion, row.ownerId(), row.providerId(), row.keyId(), row.rowVersion()) == 1;
  }

  void used(Row row, Instant now) {
    jdbc.update("UPDATE account_ai_keys SET last_used_at = ? WHERE owner_id = ? AND provider_id = ? AND key_id = ?",
      at(now), row.ownerId(), row.providerId(), row.keyId());
  }

  /** Marks the key the provider refused, or clears the mark ({@code null}), only if it is still the key that was used. */
  void refused(UUID owner, String providerId, UUID keyId, Instant when) {
    jdbc.update("UPDATE account_ai_keys SET refused_at = ? WHERE owner_id = ? AND provider_id = ? AND key_id = ?",
      when == null ? null : at(when), owner, providerId, keyId);
  }

  /** Deletes keys not used since {@code before}, counted from saving if they never were. */
  int deleteUnusedSince(Instant before) {
    return jdbc.update("DELETE FROM account_ai_keys WHERE COALESCE(last_used_at, saved_at) <= ?", at(before));
  }

  /** Deletes keys saved under a second factor that is no longer the active one. */
  int deleteWithoutTheirSecondFactor() {
    return jdbc.update("DELETE FROM account_ai_keys WHERE NOT EXISTS (SELECT 1 FROM account_second_factor f WHERE "
      + "f.owner_id = account_ai_keys.owner_id AND f.state = 'active' AND "
      + "f.confirmed_at = account_ai_keys.second_factor_confirmed_at)");
  }

  /** Every saved key, for the cleanup job. */
  List<Row> everyRow() {
    return jdbc.query("SELECT " + COLUMNS + " FROM account_ai_keys k", ROWS);
  }

  /** How many times the owner's saved keys were used since {@code since}, from the stored security events. */
  long uses(UUID owner, Instant since) {
    Long uses = jdbc.queryForObject(
      "SELECT COUNT(*) FROM security_events WHERE account_id = ? AND occurred_at > ? AND action = 'AI_KEY_USE'",
      Long.class, owner, at(since));
    return uses == null ? 0 : uses;
  }

  private static OffsetDateTime at(Instant instant) {
    return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
  }

  private static Instant instant(OffsetDateTime value) {
    return value == null ? null : value.toInstant();
  }
}
