package dev.keynest.manager.keyring;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

/**
 * Re-wraps data keys under the active master key and checks them before retirement (ADR-0026 §3).
 *
 * <p>
 * Progress is judged by the authenticated key ID inside each wrapped envelope, never by the bookkeeping
 * {@code master_key_id} column, so a database writer who edits that column cannot make a row look finished. Rows are
 * read in bounded batches by data key ID and each batch is re-wrapped in one transaction; a row is updated only if its
 * wrapped key is still the one read, so a restart simply resumes with the rows that are left. Data keys themselves never
 * change, and items are not touched.
 */
final class MasterKeySweep {

  /** Rows read, and re-wrapped in one transaction, at a time. */
  static final int BATCH_SIZE = 200;

  /**
   * What a sweep found.
   *
   * @param rewrapped        rows moved to the active master key
   * @param failed           rows that could not be re-wrapped, for example a wrapped key that does not authenticate
   * @param unreadable       rows that name the active key but do not unwrap under it
   * @param verified         whether every row now names the active key and unwraps under it: the check before
   *                         retirement
   * @param referencedKeyIds the master key IDs that rows still name after the sweep
   */
  record Result(int rewrapped, int failed, int unreadable, boolean verified, Set<String> referencedKeyIds) {
  }

  /** What the check before retirement found. */
  private record Check(int notActive, int unreadable) {
  }

  private record StoredKey(String dataKeyId, UUID userId, byte[] wrapped) {
  }

  private final JdbcTemplate jdbc;
  private final TransactionTemplate transactions;
  private final DataKeyWrapping wrapping;
  private final int batchSize;

  MasterKeySweep(JdbcTemplate jdbc, TransactionTemplate transactions, DataKeyWrapping wrapping) {
    this(jdbc, transactions, wrapping, BATCH_SIZE);
  }

  MasterKeySweep(JdbcTemplate jdbc, TransactionTemplate transactions, DataKeyWrapping wrapping, int batchSize) {
    this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    this.transactions = Objects.requireNonNull(transactions, "transactions");
    this.wrapping = Objects.requireNonNull(wrapping, "wrapping");
    if (batchSize < 1)
      throw new IllegalArgumentException("batchSize must be positive");
    this.batchSize = batchSize;
  }

  /** Re-wraps every data key that does not name {@code keyring}'s active key, then runs the check before retirement. */
  Result run(KeyringFile keyring, Instant now) {
    MasterKey active = keyring.active();
    int rewrapped = 0;
    int failed = 0;
    String after = "";
    List<StoredKey> batch;
    do {
      batch = readBatch(after);
      if (batch.isEmpty())
        break;
      after = batch.get(batch.size() - 1).dataKeyId();
      List<StoredKey> due = batch.stream()
        .filter(row -> !active.id().equals(VaultEnvelopeInventory.wrappingKeyId(row.wrapped()))).toList();
      if (!due.isEmpty()) {
        int[] counts = transactions.execute(status -> rewrap(keyring, active, due, now));
        rewrapped += counts[0];
        failed += counts[1];
      }
    } while (batch.size() == batchSize);
    Set<String> referenced = new TreeSet<>();
    Check check = verify(active, referenced);
    return new Result(rewrapped, failed, check.unreadable(), check.notActive() == 0 && check.unreadable() == 0,
      referenced);
  }

  private List<StoredKey> readBatch(String after) {
    return jdbc.query(
      "SELECT data_key_id, user_id, wrapped_key FROM user_data_keys WHERE data_key_id > ? ORDER BY data_key_id "
        + "FETCH FIRST " + batchSize + " ROWS ONLY",
      (rs, rowNumber) -> new StoredKey(rs.getString(1), rs.getObject(2, UUID.class), rs.getBytes(3)), after);
  }

  private int[] rewrap(KeyringFile keyring, MasterKey active, List<StoredKey> rows, Instant now) {
    int moved = 0;
    int failed = 0;
    byte[] activeKey = active.keyCopy();
    try {
      for (StoredKey row : rows) {
        byte[] dataKey;
        try {
          dataKey = wrapping.unwrap(row.wrapped(), row.userId(), row.dataKeyId(),
            id -> VaultKeys.unwrappingKey(keyring, id).map(MasterKey::keyCopy));
        } catch (DataKeyWrapFailure e) {
          failed++;
          continue;
        }
        try {
          byte[] rewrapped = wrapping.wrap(active.id(), activeKey, row.userId(), row.dataKeyId(), dataKey);
          moved += jdbc.update(
            "UPDATE user_data_keys SET wrapped_key = ?, master_key_id = ?, updated_at = ? "
              + "WHERE data_key_id = ? AND user_id = ? AND wrapped_key = ?",
            rewrapped, active.id(), OffsetDateTime.ofInstant(now, ZoneOffset.UTC), row.dataKeyId(), row.userId(),
            row.wrapped());
        } finally {
          Arrays.fill(dataKey, (byte) 0);
        }
      }
    } finally {
      Arrays.fill(activeKey, (byte) 0);
    }
    return new int[]{moved, failed};
  }

  /**
   * The check before retirement: every row names the active key and unwraps under it alone. Collects the master key IDs
   * rows name, so retired keys still referenced keep their bytes.
   */
  private Check verify(MasterKey active, Set<String> referenced) {
    int notActive = 0;
    int unreadable = 0;
    String after = "";
    List<StoredKey> batch;
    do {
      batch = readBatch(after);
      if (batch.isEmpty())
        break;
      after = batch.get(batch.size() - 1).dataKeyId();
      for (StoredKey row : batch) {
        String keyId = VaultEnvelopeInventory.wrappingKeyId(row.wrapped());
        referenced.add(keyId);
        if (!active.id().equals(keyId)) {
          notActive++;
          continue;
        }
        try {
          byte[] dataKey = wrapping.unwrap(row.wrapped(), row.userId(), row.dataKeyId(),
            id -> id.equals(active.id()) ? Optional.of(active.keyCopy()) : Optional.empty());
          Arrays.fill(dataKey, (byte) 0);
        } catch (DataKeyWrapFailure e) {
          unreadable++;
        }
      }
    } while (batch.size() == batchSize);
    return new Check(notActive, unreadable);
  }
}
