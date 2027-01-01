package dev.keynest.manager.runtoken;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementSetter;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

/** The {@code run_tokens} table (ADR-0043 §3). */
@Component
final class RunTokenStore {
  /** One token's row; {@code sealed} is the Seal v2 envelope of its details. */
  record Row(UUID tokenId, UUID ownerId, byte[] digest, byte[] sealed, long rowVersion, Instant createdAt,
    Instant expiresAt, Instant lastUsedAt, long uses) {
    @Override
    public String toString() {
      return "RunToken[redacted]";
    }
  }

  private static final String SELECT = "SELECT token_id, owner_id, token_digest, sealed_details, row_version, "
    + "created_at, expires_at, last_used_at, uses FROM run_tokens";
  private static final RowMapper<Row> ROWS = (rs, index) -> new Row(rs.getObject(1, UUID.class),
    rs.getObject(2, UUID.class), rs.getBytes(3), rs.getBytes(4), rs.getLong(5),
    instant(rs.getObject(6, OffsetDateTime.class)), instant(rs.getObject(7, OffsetDateTime.class)),
    instant(rs.getObject(8, OffsetDateTime.class)), rs.getLong(9));

  private static final RowMapper<UUID> IDS = (rs, index) -> rs.getObject(1, UUID.class);

  private final JdbcTemplate jdbc;

  RunTokenStore(JdbcTemplate jdbc) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
  }

  /** Takes the owner's row lock, as every write of an account does; false when the account is gone. */
  boolean lockOwner(UUID owner) {
    return !jdbc.query("SELECT id FROM users WHERE id = ? FOR UPDATE", values(owner), IDS).isEmpty();
  }

  void insert(Row row) {
    jdbc.update(
      "INSERT INTO run_tokens (token_id, owner_id, token_digest, sealed_details, row_version, created_at, "
        + "expires_at, last_used_at, uses) VALUES (?, ?, ?, ?, ?, ?, ?, NULL, 0)",
      values(row.tokenId(), row.ownerId(), row.digest(), row.sealed(), row.rowVersion(), at(row.createdAt()),
        at(row.expiresAt())));
  }

  /** The owner's tokens, newest first. */
  List<Row> all(UUID owner) {
    return jdbc.query(SELECT + " WHERE owner_id = ? ORDER BY created_at DESC, token_id", values(owner), ROWS);
  }

  Optional<Row> find(UUID owner, UUID tokenId) {
    return jdbc.query(SELECT + " WHERE owner_id = ? AND token_id = ?", values(owner, tokenId), ROWS).stream()
      .findFirst();
  }

  /** The ID and expiry of the token with this digest, without a lock. */
  Optional<UUID> live(byte[] digest, Instant now) {
    return jdbc
      .query("SELECT token_id FROM run_tokens WHERE token_digest = ? AND expires_at > ?", values(digest, at(now)), IDS)
      .stream().findFirst();
  }

  /** The token with this digest under its row lock, so a revocation waits for this use or the use sees it gone. */
  Optional<Row> lock(byte[] digest) {
    return jdbc.query(SELECT + " WHERE token_digest = ? FOR UPDATE", values(digest), ROWS).stream().findFirst();
  }

  /** Counts a use of a token whose row this transaction has locked. */
  boolean used(UUID tokenId, Instant now) {
    return jdbc.update("UPDATE run_tokens SET last_used_at = ?, uses = uses + 1 WHERE token_id = ?",
      values(at(now), tokenId)) == 1;
  }

  boolean delete(UUID owner, UUID tokenId) {
    return jdbc.update("DELETE FROM run_tokens WHERE owner_id = ? AND token_id = ?", values(owner, tokenId)) == 1;
  }

  /** Deletes exactly this version of a row. */
  boolean delete(Row row) {
    return jdbc.update("DELETE FROM run_tokens WHERE token_id = ? AND row_version = ?",
      values(row.tokenId(), row.rowVersion())) == 1;
  }

  /** The IDs of the owner's tokens, each under its row lock. */
  List<UUID> lockAll(UUID owner) {
    return jdbc.query("SELECT token_id FROM run_tokens WHERE owner_id = ? ORDER BY token_id FOR UPDATE", values(owner),
      IDS);
  }

  /** One row at a time, each on its own: a bulk delete could deadlock with a password change that locks them in order. */
  int deleteExpired(Instant now) {
    int deleted = 0;
    for (UUID tokenId : jdbc.query("SELECT token_id FROM run_tokens WHERE expires_at <= ?", values(at(now)), IDS))
      deleted += jdbc.update("DELETE FROM run_tokens WHERE token_id = ? AND expires_at <= ?", values(tokenId, at(now)));
    return deleted;
  }

  int deleteExpired(UUID owner, Instant now) {
    return jdbc.update("DELETE FROM run_tokens WHERE owner_id = ? AND expires_at <= ?", values(owner, at(now)));
  }

  /** Replaces the sealed details after a data key change; refused when the row changed meanwhile. */
  boolean reseal(Row row, byte[] sealed, long rowVersion) {
    return jdbc.update(
      "UPDATE run_tokens SET sealed_details = ?, row_version = ? WHERE token_id = ? AND row_version = ?",
      values(sealed, rowVersion, row.tokenId(), row.rowVersion())) == 1;
  }

  /** Every token, for the cleanup job. */
  List<Row> everyRow() {
    return jdbc.query(SELECT, ROWS);
  }

  /** Binds the values without Spring's parameter tracing, which would write the owner, digest and envelope to a log. */
  private static PreparedStatementSetter values(Object... values) {
    return statement -> {
      for (int index = 0; index < values.length; index++)
        statement.setObject(index + 1, values[index]);
    };
  }

  private static OffsetDateTime at(Instant instant) {
    return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
  }

  private static Instant instant(OffsetDateTime value) {
    return value == null ? null : value.toInstant();
  }
}
