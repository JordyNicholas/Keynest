package dev.keynest.manager.vault;

import dev.keynest.manager.anchor.AnchorItemState;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * What the rollback anchor records of one vault row (ADR-0025 §2): its generation, a SHA-256 digest of its envelope and a
 * SHA-256 digest of a canonical encoding of its details. The same encoding serves a row the API just wrote and a row
 * read back from the database, so both give the same state.
 *
 * <p>
 * The details encoding starts with {@value #DETAILS_LABEL} and then holds, in this order: label, username, URL, policy
 * ID, expiry, last rotation, reminder days, AAD version, creation date and last-update date. Each value is one byte, 0
 * for absent or 1 for present, followed when present by a text as a 4-byte big-endian length and its UTF-8 bytes, a
 * date as 8 bytes of UTC microseconds since the epoch, or a number as 4 bytes, all big-endian. The owning user is
 * covered by the log the row belongs to, and the Seal format by the envelope digest.
 */
record VaultAnchorRow(UUID id, UUID userId, long generation, byte[] envelope, String label, String username, String url,
  String policyId, Instant expiresAt, Instant lastRotatedAt, Integer notifyBeforeDays, Integer aadVersion,
  Instant createdAt, Instant updatedAt) {

  static final String DETAILS_LABEL = "keynest-anchor/v1/details";

  /** The columns {@link #read} expects, for a query on {@code vault_items}. */
  static final String COLUMNS = "id, user_id, generation, envelope_bytes, label, username, url, policy_id, expires_at, "
    + "last_rotated_at, notify_before_days, aad_version, created_at, updated_at";

  static VaultAnchorRow of(VaultItem item) {
    return new VaultAnchorRow(item.getId(), item.getUserId(), item.getGeneration(), item.getEnvelopeBytes(),
      item.getLabel(), item.getUsername(), item.getUrl(), item.getPolicyId(), item.getExpiresAt(),
      item.getLastRotatedAt(), item.getNotifyBeforeDays(), item.getAadVersion(), item.getCreatedAt(),
      item.getUpdatedAt());
  }

  /** Reads one row selected with {@link #COLUMNS}. */
  static VaultAnchorRow read(ResultSet row) throws SQLException {
    return new VaultAnchorRow(row.getObject("id", UUID.class), row.getObject("user_id", UUID.class),
      row.getLong("generation"), row.getBytes("envelope_bytes"), row.getString("label"), row.getString("username"),
      row.getString("url"), row.getString("policy_id"), instant(row, "expires_at"), instant(row, "last_rotated_at"),
      integer(row, "notify_before_days"), integer(row, "aad_version"), instant(row, "created_at"),
      instant(row, "updated_at"));
  }

  /** The state the anchor records for this row. */
  AnchorItemState state() {
    return new AnchorItemState(generation, sha256(envelope), sha256(details()));
  }

  /** The details digest alone, for a row read without its envelope. */
  byte[] detailsDigest() {
    return sha256(details());
  }

  byte[] details() {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.writeBytes(DETAILS_LABEL.getBytes(StandardCharsets.US_ASCII));
    text(out, label);
    text(out, username);
    text(out, url);
    text(out, policyId);
    date(out, expiresAt);
    date(out, lastRotatedAt);
    number(out, notifyBeforeDays);
    number(out, aadVersion);
    date(out, createdAt);
    date(out, updatedAt);
    return out.toByteArray();
  }

  private static void text(ByteArrayOutputStream out, String value) {
    if (value == null) {
      out.write(0);
      return;
    }
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    out.write(1);
    out.writeBytes(ByteBuffer.allocate(4).putInt(bytes.length).array());
    out.writeBytes(bytes);
  }

  private static void date(ByteArrayOutputStream out, Instant value) {
    if (value == null) {
      out.write(0);
      return;
    }
    long micros = Math.addExact(Math.multiplyExact(value.getEpochSecond(), 1_000_000L), value.getNano() / 1_000);
    out.write(1);
    out.writeBytes(ByteBuffer.allocate(8).putLong(micros).array());
  }

  private static void number(ByteArrayOutputStream out, Integer value) {
    if (value == null) {
      out.write(0);
      return;
    }
    out.write(1);
    out.writeBytes(ByteBuffer.allocate(4).putInt(value).array());
  }

  private static byte[] sha256(byte[] bytes) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(bytes);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  private static Instant instant(ResultSet row, String column) throws SQLException {
    OffsetDateTime value = row.getObject(column, OffsetDateTime.class);
    return VaultItem.stored(value == null ? null : value.toInstant());
  }

  private static Integer integer(ResultSet row, String column) throws SQLException {
    int value = row.getInt(column);
    return row.wasNull() ? null : value;
  }

  @Override
  public String toString() {
    return "VaultAnchorRow[redacted]";
  }
}
