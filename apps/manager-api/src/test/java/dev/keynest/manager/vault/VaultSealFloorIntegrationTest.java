package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.config.VaultKeyProperties;
import dev.keynest.manager.policy.AccountPasswordPolicyService;
import dev.keynest.manager.testing.TestAccounts;
import dev.keynest.seal.KeynestSeal;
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
 * ADR-0024 §5 format floor: with {@code seal-floor=v2}, every read refuses v1 envelopes, also when a database writer
 * plants a v1 envelope and records it as v2. Starts on a database of its own, which has no pending rows.
 */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.vault.seal-format=v2",
  "keynest.vault.seal-floor=v2", "keynest.vault.automatic-floors=false",
  "spring.datasource.url=jdbc:h2:mem:seal-floor;MODE=PostgreSQL;DB_CLOSE_DELAY=-1"})
class VaultSealFloorIntegrationTest {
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
    owner = auth.requireUser("Bearer "
      + accounts.register("floor-" + UUID.randomUUID() + "@example.invalid", "Synthetic master passphrase!42").token());
  }

  private UUID planted(boolean v2) {
    UUID id = UUID.randomUUID();
    String policy = policies.effective(owner).id();
    byte[] aad = VaultItemAad.itemV1(owner.getId(), id, policy);
    byte[] key = HexFormat.of().parseHex(keys.getKeyHex());
    byte[] secret = "planted-Secret-1!".getBytes(StandardCharsets.UTF_8);
    var seal = new KeynestSeal();
    byte[] envelope = v2
      ? seal.sealV2(secret, key, keys.getKeyId(), aad).toBytes()
      : seal.seal(secret, key, keys.getKeyId(), aad).toBytes();
    Instant now = Instant.now();
    items.save(new VaultItem(id, owner.getId(), "Planted " + id, null, null, envelope, policy,
      VaultItemAad.VERSION_ITEM_V1, null, now, 14, now, now));
    return id;
  }

  @Test
  void newWritesAreV2AndReveal() {
    UUID id = vault
      .create(owner,
        new VaultService.CreateVaultItemRequest("Floor new", null, null, "aB2#peachC3$deF4%", false, null, null, 14))
      .id();
    assertThat(items.findById(id).orElseThrow().getEnvelopeBytes()[0]).isEqualTo((byte) 2);
    assertThat(vault.reveal(owner, id).password()).isEqualTo("aB2#peachC3$deF4%");
    assertThat(vault.reveal(owner, planted(true)).password()).isEqualTo("planted-Secret-1!");
  }

  @Test
  void aPlantedV1EnvelopeIsRefusedEvenWhenRecordedAsV2() {
    UUID downgraded = planted(false);
    assertThatThrownBy(() -> vault.reveal(owner, downgraded)).isInstanceOf(SealFormatException.class);
    jdbc.update("update vault_items set seal_version = 2 where id = ?", downgraded);
    // The Seal floor's startup check no longer sees it; the read still refuses it.
    assertThat(items.countSealFloorPending()).isZero();
    assertThatThrownBy(() -> vault.reveal(owner, downgraded)).isInstanceOf(SealFormatException.class);
    items.deleteById(downgraded);
  }
}
