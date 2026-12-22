package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.config.VaultKeyProperties;
import dev.keynest.manager.policy.AccountPasswordPolicyService;
import dev.keynest.manager.testing.TestAccounts;
import dev.keynest.seal.KeynestSeal;
import dev.keynest.seal.SealAuthenticationException;
import dev.keynest.seal.SealFormatException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * ADR-0025 §1 item AAD v2: every write binds the envelope to its row's generation, so a database writer cannot put back
 * an older envelope, wind the generation back or move an envelope to another item; and with
 * {@code keynest.vault.aad-floor=v2} every read refuses rows below item AAD v2, also when a database writer rewrites
 * {@code aad_version}. The keyring stays off so the anchor does not answer first. A database of its own starts empty,
 * so the floor guard lets it start.
 */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.keyring.enabled=false",
  "keynest.vault.seal-format=v2", "keynest.vault.seal-floor=v2", "keynest.vault.aad-floor=v2",
  "spring.datasource.url=jdbc:h2:mem:item-aad-v2;MODE=PostgreSQL;DB_CLOSE_DELAY=-1"})
class VaultItemGenerationIntegrationTest {
  private static final String FIRST = "aB2#peachC3$deF4%";
  private static final String SECOND = "aB2#mangoC3$deF4%";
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
  @Autowired
  JdbcTemplate jdbc;
  private UserAccount owner;

  @BeforeEach
  void owner() {
    owner = auth.requireUser("Bearer " + accounts
      .register("generation-" + UUID.randomUUID() + "@example.invalid", "Synthetic master passphrase!42").token());
  }

  private UUID create(String secret) {
    return vault.create(owner, new VaultService.CreateVaultItemRequest("Generation " + UUID.randomUUID(), null, null,
      secret, false, null, null, 14)).id();
  }

  private void rotate(UUID id, String secret) {
    vault.update(owner, id, new VaultService.UpdateVaultItemRequest(null, null, null, secret, null, null, null, null));
  }

  private byte[] envelope(UUID id) {
    return items.findById(id).orElseThrow().getEnvelopeBytes().clone();
  }

  @Test
  void writesAreBoundToEachNewGenerationAndStillReveal() {
    UUID id = create(FIRST);
    VaultItem created = items.findById(id).orElseThrow();
    // ADR-0035 §3: item AAD v3 binds the generation as v2 does.
    assertThat(created.getAadVersion()).isEqualTo(VaultItemAad.VERSION_ITEM_V3);
    assertThat(created.getGeneration()).isEqualTo(1);
    assertThat(vault.reveal(owner, id).password()).isEqualTo(FIRST);
    // ADR-0025 §3: the reveal reports the generation the decryption proved, for the browser check.
    assertThat(vault.reveal(owner, id).generation()).isEqualTo(1L);

    rotate(id, SECOND);
    VaultItem rotated = items.findById(id).orElseThrow();
    assertThat(rotated.getGeneration()).isEqualTo(2);
    assertThat(rotated.getAadVersion()).isEqualTo(VaultItemAad.VERSION_ITEM_V3);
    assertThat(vault.reveal(owner, id).password()).isEqualTo(SECOND);
    assertThat(vault.reveal(owner, id).generation()).isEqualTo(2L);

    // ADR-0035 §1: an edit that keeps the secret is a new generation too, with the same secret sealed again.
    byte[] beforeRename = envelope(id);
    vault.update(owner, id,
      new VaultService.UpdateVaultItemRequest("Renamed", null, null, null, null, null, null, null));
    assertThat(items.findById(id).orElseThrow().getGeneration()).isEqualTo(3);
    assertThat(envelope(id)).isNotEqualTo(beforeRename);
    assertThat(vault.reveal(owner, id).password()).isEqualTo(SECOND);
    assertThat(vault.reveal(owner, id).generation()).isEqualTo(3L);
    assertThat(vault.get(owner, id).label()).isEqualTo("Renamed");
  }

  @Test
  void anOlderEnvelopePutBackUnderTheCurrentGenerationIsRefused() {
    UUID id = create(FIRST);
    byte[] older = envelope(id);
    rotate(id, SECOND);
    jdbc.update("update vault_items set envelope_bytes = ? where id = ?", older, id);
    assertThat(items.findById(id).orElseThrow().getGeneration()).isEqualTo(2);
    assertThatThrownBy(() -> vault.reveal(owner, id)).isInstanceOf(SealAuthenticationException.class);
  }

  @Test
  void theCurrentEnvelopeUnderAnOlderGenerationIsRefused() {
    UUID id = create(FIRST);
    rotate(id, SECOND);
    jdbc.update("update vault_items set generation = 1 where id = ?", id);
    // ADR-0035 §1: the sealed metadata binds the generation too, so it is refused before the password is opened.
    assertThatThrownBy(() -> vault.reveal(owner, id)).isInstanceOf(VaultItemMetadataUnreadable.class);
    // A later generation than the envelope was sealed for fails the same way.
    jdbc.update("update vault_items set generation = 3 where id = ?", id);
    assertThatThrownBy(() -> vault.reveal(owner, id)).isInstanceOf(VaultItemMetadataUnreadable.class);
  }

  @Test
  void aWholeRowRollbackStillOpensWithoutTheAnchor() {
    // The documented limit of item AAD v2 alone (ADR-0025 §1): putting back an older envelope together with its own
    // generation opens, which is what the per-user anchor and the browser check are for. Pinned so a change is seen.
    UUID id = create(FIRST);
    byte[] older = envelope(id);
    byte[] olderMetadata = items.findById(id).orElseThrow().getMetadataEnvelope().clone();
    rotate(id, SECOND);
    // ADR-0035: the whole row includes its sealed metadata.
    jdbc.update("update vault_items set envelope_bytes = ?, metadata_envelope = ?, generation = 1 where id = ?", older,
      olderMetadata, id);
    VaultService.VaultItemSecretView rolledBack = vault.reveal(owner, id);
    assertThat(rolledBack.password()).isEqualTo(FIRST);
    // The reveal reports the lower generation, which is what the browser check compares (ADR-0025 §3).
    assertThat(rolledBack.generation()).isEqualTo(1L);
  }

  @Test
  void anEnvelopeMovedToAnotherItemIsRefusedEvenAtTheSameGeneration() {
    UUID source = create(FIRST);
    UUID target = create(SECOND);
    jdbc.update("update vault_items set envelope_bytes = ? where id = ?", envelope(source), target);
    assertThat(items.findById(target).orElseThrow().getGeneration()).isEqualTo(1);
    assertThatThrownBy(() -> vault.reveal(owner, target)).isInstanceOf(SealAuthenticationException.class);
  }

  @Test
  void theAadFloorRefusesRowsBelowItemAadV2EvenWhenTheRecordedVersionIsRewritten() {
    UUID id = UUID.randomUUID();
    String policy = policies.effective(owner).id();
    byte[] key = HexFormat.of().parseHex(keys.getKeyHex());
    byte[] envelope = new KeynestSeal().sealV2("planted-Secret-1!".getBytes(StandardCharsets.UTF_8), key,
      keys.getKeyId(), VaultItemAad.itemV1(owner.getId(), id, policy)).toBytes();
    Instant now = Instant.now();
    items.save(new VaultItem(id, owner.getId(), "Planted " + id, null, null, envelope, policy,
      VaultItemAad.VERSION_ITEM_V1, null, now, 14, now, now));
    try {
      assertThat(items.countAadFloorPending()).isEqualTo(1);
      assertThatThrownBy(() -> vault.reveal(owner, id)).isInstanceOf(SealFormatException.class);
      jdbc.update("update vault_items set aad_version = null where id = ?", id);
      assertThatThrownBy(() -> vault.reveal(owner, id)).isInstanceOf(SealFormatException.class);
      // Recorded as v2, the read uses item AAD v2, which the item AAD v1 envelope does not open under.
      jdbc.update("update vault_items set aad_version = 2 where id = ?", id);
      assertThat(items.countAadFloorPending()).isZero();
      assertThatThrownBy(() -> vault.reveal(owner, id)).isInstanceOf(SealAuthenticationException.class);
    } finally {
      items.deleteById(id);
    }
  }
}
