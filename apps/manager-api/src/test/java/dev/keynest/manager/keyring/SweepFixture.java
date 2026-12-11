package dev.keynest.manager.keyring;

import dev.keynest.seal.KeynestSeal;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

/**
 * An in-memory {@code user_data_keys} table with the columns the sweep reads and writes, and helpers to fill it with
 * synthetic data keys wrapped under chosen master keys.
 */
final class SweepFixture {

  static final Instant NOW = Instant.parse("2026-12-11T20:00:00Z");

  final JdbcTemplate jdbc;
  final TransactionTemplate transactions;
  final DataKeyWrapping wrapping = new DataKeyWrapping(new KeynestSeal());
  private final SecureRandom random = new SecureRandom();

  SweepFixture() {
    var dataSource = new DriverManagerDataSource(
      "jdbc:h2:mem:sweep-" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
    jdbc = new JdbcTemplate(dataSource);
    transactions = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    jdbc.execute("CREATE TABLE user_data_keys (data_key_id VARCHAR(35) NOT NULL PRIMARY KEY, user_id UUID NOT NULL, "
      + "wrapped_key BYTEA NOT NULL, master_key_id VARCHAR(35) NOT NULL, updated_at TIMESTAMP WITH TIME ZONE NOT NULL)");
  }

  MasterKeySweep sweep(int batchSize) {
    return new MasterKeySweep(jdbc, transactions, wrapping, batchSize);
  }

  /** Stores a new random data key for a new user, wrapped under {@code master}; returns its data key ID. */
  String store(MasterKey master) {
    return store(master, UUID.randomUUID());
  }

  String store(MasterKey master, UUID userId) {
    byte[] idBytes = new byte[16];
    random.nextBytes(idBytes);
    String dataKeyId = KeyringKeyIds.dataKeyId(idBytes);
    byte[] dataKey = dataKey(dataKeyId);
    byte[] masterKey = master.keyCopy();
    try {
      jdbc.update(
        "INSERT INTO user_data_keys (data_key_id, user_id, wrapped_key, master_key_id, updated_at) VALUES (?, ?, ?, ?, ?)",
        dataKeyId, userId, wrapping.wrap(master.id(), masterKey, userId, dataKeyId, dataKey), master.id(),
        OffsetDateTime.ofInstant(NOW.minusSeconds(86_400), ZoneOffset.UTC));
    } finally {
      Arrays.fill(masterKey, (byte) 0);
    }
    return dataKeyId;
  }

  /** The synthetic data key of {@code dataKeyId}: derived from the ID, so a test can check it never changes. */
  static byte[] dataKey(String dataKeyId) {
    byte[] key = new byte[32];
    byte[] id = HexFormat.of().parseHex(dataKeyId.substring(3));
    System.arraycopy(id, 0, key, 0, 16);
    System.arraycopy(id, 0, key, 16, 16);
    key[0] ^= 0x5a;
    return key;
  }

  /** The master key ID inside the stored envelope of {@code dataKeyId}. */
  String wrappingKeyId(String dataKeyId) {
    return VaultEnvelopeInventory.wrappingKeyId(wrapped(dataKeyId));
  }

  byte[] wrapped(String dataKeyId) {
    return jdbc.queryForObject("SELECT wrapped_key FROM user_data_keys WHERE data_key_id = ?", byte[].class, dataKeyId);
  }

  String column(String dataKeyId) {
    return jdbc.queryForObject("SELECT master_key_id FROM user_data_keys WHERE data_key_id = ?", String.class,
      dataKeyId);
  }

  UUID user(String dataKeyId) {
    return jdbc.queryForObject("SELECT user_id FROM user_data_keys WHERE data_key_id = ?", UUID.class, dataKeyId);
  }

  /** Unwraps the stored data key with {@code master} alone. */
  byte[] unwrapWith(String dataKeyId, MasterKey master) {
    return wrapping.unwrap(wrapped(dataKeyId), user(dataKeyId), dataKeyId,
      id -> id.equals(master.id()) ? java.util.Optional.of(master.keyCopy()) : java.util.Optional.empty());
  }

  List<String> ids() {
    return jdbc.queryForList("SELECT data_key_id FROM user_data_keys ORDER BY data_key_id", String.class);
  }

  /** A keyring with an active key, a pending key and, in order, extra keys in the given states. */
  static KeyringFile keyring(long counter, Instant lastBackup, MasterKey... extra) {
    List<MasterKey> keys = new java.util.ArrayList<>();
    keys.add(master(MasterKeyState.ACTIVE, NOW.minusSeconds(3600)));
    keys.add(master(MasterKeyState.PENDING, NOW.minusSeconds(3600)));
    keys.addAll(List.of(extra));
    byte[] epoch = new byte[16];
    epoch[0] = 9;
    return new KeyringFile(epoch, counter, lastBackup, keys);
  }

  static MasterKey master(MasterKeyState state, Instant since) {
    SecureRandom random = new SecureRandom();
    byte[] id = new byte[16];
    random.nextBytes(id);
    byte[] key = new byte[32];
    random.nextBytes(key);
    return new MasterKey(KeyringKeyIds.masterKeyId(id), state, false, since.minusSeconds(60), since, key);
  }
}
