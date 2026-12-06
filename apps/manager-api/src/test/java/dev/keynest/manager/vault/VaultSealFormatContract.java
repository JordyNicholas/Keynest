package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.config.VaultKeyProperties;
import dev.keynest.manager.policy.AccountPasswordPolicyService;
import dev.keynest.manager.testing.TestAccounts;
import dev.keynest.seal.KeynestSeal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * ADR-0024 Manager writer switch and dual read. Each subclass runs one writer setting; both must read v1 (item AAD v1
 * and legacy {@code policyId} AAD) and v2 rows side by side.
 */
abstract class VaultSealFormatContract {
  static final String ACCOUNT = "Synthetic master passphrase!42";
  static final String SECRET = "aB2#mangoC3$deF4%";
  static final String OTHER = "Zq9!kiwiR8@stU7&";
  @Autowired
  TestAccounts accounts;
  @Autowired
  AuthService auth;
  @Autowired
  VaultService vault;
  @Autowired
  VaultItemRepository items;
  @Autowired
  VaultKeyProperties keys;
  @Autowired
  AccountPasswordPolicyService policies;
  final KeynestSeal seal = new KeynestSeal();
  UserAccount owner;

  /** The first envelope byte new writes must use. */
  abstract byte writtenVersion();

  @BeforeEach
  void owner() {
    owner = auth
      .requireUser("Bearer " + accounts.register("seal-" + UUID.randomUUID() + "@example.invalid", ACCOUNT).token());
  }

  private byte[] key() {
    return HexFormat.of().parseHex(keys.getKeyHex());
  }

  private UUID insert(byte[] envelope, String policyId, Integer aadVersion) {
    UUID id = UUID.randomUUID();
    Instant now = Instant.now();
    items.save(new VaultItem(id, owner.getId(), "Synthetic " + id, null, null, envelope, policyId, aadVersion, null,
      now, 14, now, now));
    return id;
  }

  private UUID insertItemV1(boolean v2, String secret) {
    UUID id = UUID.randomUUID();
    String policy = policies.effective(owner).id();
    byte[] aad = VaultItemAad.itemV1(owner.getId(), id, policy);
    byte[] plaintext = secret.getBytes(StandardCharsets.UTF_8);
    byte[] envelope = v2
      ? seal.sealV2(plaintext, key(), keys.getKeyId(), aad).toBytes()
      : seal.seal(plaintext, key(), keys.getKeyId(), aad).toBytes();
    Instant now = Instant.now();
    items.save(new VaultItem(id, owner.getId(), "Synthetic " + id, null, null, envelope, policy,
      VaultItemAad.VERSION_ITEM_V1, null, now, 14, now, now));
    return id;
  }

  @Test
  void newWritesUseTheConfiguredFormatAndReveal() {
    UUID id = vault.create(owner,
      new VaultService.CreateVaultItemRequest("Synthetic new", null, null, SECRET, false, null, null, 14)).id();
    assertThat(items.findById(id).orElseThrow().getEnvelopeBytes()[0]).isEqualTo(writtenVersion());
    assertThat(vault.reveal(owner, id).password()).isEqualTo(SECRET);
  }

  @Test
  void mixedV1AndV2RowsBothReveal() {
    UUID v1 = insertItemV1(false, SECRET);
    UUID v2 = insertItemV1(true, OTHER);
    assertThat(vault.reveal(owner, v1).password()).isEqualTo(SECRET);
    assertThat(vault.reveal(owner, v2).password()).isEqualTo(OTHER);
  }

  @Test
  void legacyPolicyIdRowsStillReveal() {
    String policy = "keynest.default.v1";
    UUID legacy = insert(seal
      .seal(SECRET.getBytes(StandardCharsets.UTF_8), key(), keys.getKeyId(), policy.getBytes(StandardCharsets.UTF_8))
      .toBytes(), policy, null);
    assertThat(vault.reveal(owner, legacy).password()).isEqualTo(SECRET);
  }

  @Test
  void aPasswordUpdateResealsUnderTheConfiguredFormat() {
    UUID v1 = insertItemV1(false, SECRET);
    vault.update(owner, v1, new VaultService.UpdateVaultItemRequest(null, null, null, OTHER, null, null, null, null));
    assertThat(items.findById(v1).orElseThrow().getEnvelopeBytes()[0]).isEqualTo(writtenVersion());
    assertThat(vault.reveal(owner, v1).password()).isEqualTo(OTHER);
  }

  @Test
  void aTamperedV2HeaderOrAMovedV2RowIsRefused() {
    UUID v2 = insertItemV1(true, SECRET);
    VaultItem row = items.findById(v2).orElseThrow();
    byte[] tampered = row.getEnvelopeBytes().clone();
    tampered[5] ^= 0x01; // first key ID byte: authenticated in v2
    row.setEnvelopeBytes(tampered);
    items.save(row);
    assertThatThrownBy(() -> vault.reveal(owner, v2)).isInstanceOf(IllegalArgumentException.class);

    // The same v2 envelope moved to another item fails item AAD v1.
    UUID source = insertItemV1(true, OTHER);
    UUID target = insertItemV1(true, SECRET);
    VaultItem targetRow = items.findById(target).orElseThrow();
    targetRow.setEnvelopeBytes(items.findById(source).orElseThrow().getEnvelopeBytes());
    items.save(targetRow);
    assertThatThrownBy(() -> vault.reveal(owner, target)).isInstanceOf(IllegalArgumentException.class);
  }
}
