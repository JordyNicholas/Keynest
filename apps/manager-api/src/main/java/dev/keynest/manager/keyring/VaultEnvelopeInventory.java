package dev.keynest.manager.keyring;

import dev.keynest.seal.SealV2Envelope;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * What the stored vault items refer to, from each envelope's own key ID (ADR-0026 §2): items under a per-user data key
 * ({@code dk:}) and items under the legacy key (Seal v1, or Seal v2 with any other key ID). A row that does not parse
 * counts as legacy, the only key it could have been sealed with. Read once at startup; nothing is logged.
 *
 * @param rows                 every vault row
 * @param dataKeyEnvelopes     rows whose Seal v2 key ID is a data key ID
 * @param legacyEnvelopes      all other rows
 * @param userDataKeyRows      rows in {@code user_data_keys}
 */
record VaultEnvelopeInventory(long rows, long dataKeyEnvelopes, long legacyEnvelopes, long userDataKeyRows) {

  static VaultEnvelopeInventory read(JdbcTemplate jdbc) {
    long[] counts = new long[2];
    jdbc.query("SELECT envelope_bytes FROM vault_items", resultSet -> {
      if (refersToDataKey(resultSet.getBytes(1)))
        counts[0]++;
      else
        counts[1]++;
    });
    Long keys = jdbc.queryForObject("SELECT COUNT(*) FROM user_data_keys", Long.class);
    return new VaultEnvelopeInventory(counts[0] + counts[1], counts[0], counts[1], keys == null ? 0 : keys);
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

  /** Data keys are in use: the keyring file must exist, and the keyring cannot be switched off. */
  boolean dataKeysInUse() {
    return dataKeyEnvelopes > 0 || userDataKeyRows > 0;
  }
}
