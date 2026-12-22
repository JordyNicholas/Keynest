package dev.keynest.manager.keyring;

import dev.keynest.seal.SealV2Envelope;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * What the stored vault items refer to, from each envelope's own key ID (ADR-0026 §2): items under a per-user data key
 * ({@code dk:}) and items under the legacy key (Seal v1, or Seal v2 with any other key ID). A row that does not parse
 * counts as legacy, the only key it could have been sealed with. Also the master key IDs that the stored data keys are
 * wrapped with, from each wrapped envelope's authenticated key ID. Read once at startup; nothing is logged.
 *
 * @param rows             every vault row and every second-factor secret (ADR-0029)
 * @param dataKeyEnvelopes rows whose Seal v2 key ID is a data key ID
 * @param legacyEnvelopes  all other rows
 * @param userDataKeyRows  rows in {@code user_data_keys}
 * @param wrappingKeyIds   the master key IDs that wrap those rows; {@link #UNREADABLE} for a row that does not parse
 */
record VaultEnvelopeInventory(long rows, long dataKeyEnvelopes, long legacyEnvelopes, long userDataKeyRows,
  Set<String> wrappingKeyIds) {

  /** Stands for a wrapped key whose envelope does not parse; no keyring key has this ID. */
  static final String UNREADABLE = "(unreadable)";
  /** Rows fetched at a time, so a large vault is never held in memory at once. */
  static final int FETCH_SIZE = 500;

  VaultEnvelopeInventory {
    wrappingKeyIds = Collections
      .unmodifiableSet(new TreeSet<>(Objects.requireNonNull(wrappingKeyIds, "wrappingKeyIds")));
  }

  /** An inventory whose data keys, if any, are all wrapped with keys the keyring has. */
  VaultEnvelopeInventory(long rows, long dataKeyEnvelopes, long legacyEnvelopes, long userDataKeyRows) {
    this(rows, dataKeyEnvelopes, legacyEnvelopes, userDataKeyRows, Set.of());
  }

  static VaultEnvelopeInventory read(JdbcTemplate jdbc) {
    long[] counts = new long[2];
    Set<String> wrappingKeyIds = new TreeSet<>();
    long[] keys = new long[1];
    jdbc.execute((ConnectionCallback<Void>) connection -> {
      // PostgreSQL streams rows with a fetch size only inside a transaction; startup runs outside one.
      boolean autoCommit = connection.getAutoCommit();
      if (autoCommit)
        connection.setAutoCommit(false);
      try {
        scan(connection, "SELECT envelope_bytes FROM vault_items", envelope -> {
          if (refersToDataKey(envelope))
            counts[0]++;
          else
            counts[1]++;
        });
        // ADR-0035 §5: sealed metadata is written under the same key as its row's password, so it counts only when it
        // names the legacy key where the password does not (a database writer or a mixed restore): that row still needs
        // the legacy key.
        scan(connection,
          "SELECT envelope_bytes, metadata_envelope FROM vault_items WHERE metadata_envelope IS NOT NULL",
          (password, metadata) -> {
            if (refersToDataKey(password) && !refersToDataKey(metadata))
              counts[1]++;
          });
        // Second-factor secrets (ADR-0029) are sealed with the same keys, so they count as stored items here: they
        // hold the legacy floor and keep the legacy key needed until they move.
        scan(connection, "SELECT sealed_secret FROM account_second_factor", envelope -> {
          if (refersToDataKey(envelope))
            counts[0]++;
          else
            counts[1]++;
        });
        scan(connection, "SELECT wrapped_key FROM user_data_keys", wrapped -> {
          keys[0]++;
          wrappingKeyIds.add(wrappingKeyId(wrapped));
        });
      } finally {
        if (autoCommit) {
          connection.rollback();
          connection.setAutoCommit(true);
        }
      }
      return null;
    });
    return new VaultEnvelopeInventory(counts[0] + counts[1], counts[0], counts[1], keys[0], wrappingKeyIds);
  }

  /**
   * Clears {@code data_key_sealed} on rows that record a data key but whose envelope does not name one, so the
   * migration visits them again. Bookkeeping only; returns how many rows changed.
   */
  static int clearStaleDataKeyMarks(JdbcTemplate jdbc) {
    List<UUID> stale = new ArrayList<>();
    jdbc.query("SELECT id, envelope_bytes, metadata_envelope FROM vault_items WHERE data_key_sealed = TRUE",
      resultSet -> {
        byte[] metadata = resultSet.getBytes(3);
        // ADR-0035 §5: the mark covers both envelopes.
        if (!refersToDataKey(resultSet.getBytes(2)) || metadata != null && !refersToDataKey(metadata))
          stale.add(resultSet.getObject(1, UUID.class));
      });
    int changed = 0;
    for (UUID id : stale)
      changed += jdbc.update("UPDATE vault_items SET data_key_sealed = NULL WHERE id = ?", id);
    return changed;
  }

  private interface RowBytes {
    void accept(byte[] bytes);
  }

  private interface RowPair {
    void accept(byte[] first, byte[] second);
  }

  private static void scan(Connection connection, String sql, RowPair rows) throws java.sql.SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setFetchSize(FETCH_SIZE);
      try (ResultSet resultSet = statement.executeQuery()) {
        while (resultSet.next())
          rows.accept(resultSet.getBytes(1), resultSet.getBytes(2));
      }
    }
  }

  private static void scan(Connection connection, String sql, RowBytes rows) throws java.sql.SQLException {
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setFetchSize(FETCH_SIZE);
      try (ResultSet resultSet = statement.executeQuery()) {
        while (resultSet.next())
          rows.accept(resultSet.getBytes(1));
      }
    }
  }

  static boolean refersToDataKey(byte[] envelope) {
    if (envelope == null || envelope.length == 0 || envelope[0] != SealV2Envelope.VERSION_V2)
      return false;
    try {
      return SealV2Envelope.fromBytes(envelope).keyId().startsWith(KeyringKeyIds.DATA_PREFIX);
    } catch (RuntimeException e) {
      return false;
    }
  }

  /** The data key ID {@code envelope} names: a Seal v2 envelope whose key ID is a {@code dk:} ID. */
  static Optional<String> dataKeyIdOf(byte[] envelope) {
    if (envelope == null || envelope.length == 0 || envelope[0] != SealV2Envelope.VERSION_V2)
      return Optional.empty();
    try {
      String keyId = SealV2Envelope.fromBytes(envelope).keyId();
      return KeyringKeyIds.isDataKeyId(keyId) ? Optional.of(keyId) : Optional.empty();
    } catch (RuntimeException e) {
      return Optional.empty();
    }
  }

  /** The master key ID a wrapped data key names, or {@link #UNREADABLE}. */
  static String wrappingKeyId(byte[] wrapped) {
    if (wrapped == null || wrapped.length == 0 || wrapped[0] != SealV2Envelope.VERSION_V2)
      return UNREADABLE;
    try {
      return SealV2Envelope.fromBytes(wrapped).keyId();
    } catch (RuntimeException e) {
      return UNREADABLE;
    }
  }

  /** Data keys are in use: the keyring file must exist, and the keyring cannot be switched off. */
  boolean dataKeysInUse() {
    return dataKeyEnvelopes > 0 || userDataKeyRows > 0;
  }
}
