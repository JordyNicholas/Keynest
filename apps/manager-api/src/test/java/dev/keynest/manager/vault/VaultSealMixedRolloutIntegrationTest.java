package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.config.VaultKeyProperties;
import dev.keynest.manager.policy.AccountPasswordPolicyService;
import dev.keynest.manager.testing.TestAccounts;
import dev.keynest.manager.vault.export.EncryptedVaultBackup;
import dev.keynest.seal.KeynestSeal;
import dev.keynest.seal.SealAuthenticationException;
import dev.keynest.seal.SealEnvelope;
import dev.keynest.seal.SealV2Envelope;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * #449, ADR-0024 required evidence §2 and §3 at Manager level, during a rollout with the v2 writer on:
 * <ul>
 * <li>mixed v1 and v2 rows (legacy {@code policyId} AAD, item AAD v1 on both formats, item AAD v2) reveal, export into
 * one native backup and restore, and the restored items are sealed by the receiving writer;</li>
 * <li>a rewrapped item (a row the migration moved to Seal v2) still reveals, exports and restores;</li>
 * <li>cross-version: a stored v2 body re-encoded as a well-formed v1 envelope, and a v1 body as a well-formed v2
 * envelope, fails authentication on reveal in a legacy row, an item AAD v1 row and an item AAD v2 row, and in the
 * migration wherever the row is pending for it; the migration leaves every such row as it found it.</li>
 * </ul>
 * Legacy rows exist only with the environment key, so the keyring stays off (ADR-0026 keyring-off mode).
 */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.keyring.enabled=false",
  "keynest.vault.seal-format=v2",
  "spring.datasource.url=jdbc:h2:mem:seal-mixed-rollout-${random.uuid};MODE=PostgreSQL;DB_CLOSE_DELAY=-1"})
class VaultSealMixedRolloutIntegrationTest {
  private static final String ACCOUNT = "Synthetic master passphrase!42";
  private static final String PHRASE = "Synthetic portable file passphrase";
  private static final String LEGACY_POLICY = "keynest.default.v1";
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
  VaultSealMigrator migrator;
  @Autowired
  VaultExportSnapshots exports;
  @Autowired
  EncryptedVaultBackup backups;
  @Autowired
  VaultRestoreService restore;
  private final KeynestSeal seal = new KeynestSeal();
  UserAccount owner;
  private UserAccount receiver;

  @BeforeEach
  void owners() {
    owner = register();
    receiver = register();
  }

  /** The Seal format the receiving writer seals new and restored items with. */
  int writerSealVersion() {
    return 2;
  }

  /** Moves one row to Seal v2 with item AAD v2, as the migration does. */
  void rewrap(UUID id) {
    assertThat(migrator.migrate(id)).isEqualTo(VaultSealMigrator.Outcome.MIGRATED);
  }

  @Test
  void mixedV1AndV2RowsRevealExportAndRestoreTogether() {
    Map<UUID, String> secrets = new HashMap<>();
    secrets.put(legacy("legacy-Secret-1!"), "legacy-Secret-1!");
    secrets.put(itemV1("itemv1-Secret-2@", false), "itemv1-Secret-2@");
    secrets.put(itemV1("itemv1v2-Secret-3#", true), "itemv1v2-Secret-3#");
    secrets.put(current("current-Secret-4$"), "current-Secret-4$");
    UUID written = vault.create(owner, new VaultService.CreateVaultItemRequest("Synthetic written", null, null,
      "written-Secret-5%", false, null, null, null)).id();
    secrets.put(written, "written-Secret-5%");
    assertThat(items.findById(written).orElseThrow().getEnvelopeBytes()[0]).isEqualTo((byte) writerSealVersion());
    assertThat(formats(secrets.keySet())).containsExactlyInAnyOrder((byte) 1, (byte) 1, (byte) 2, (byte) 2,
      (byte) writerSealVersion());

    secrets.forEach((id, secret) -> assertThat(vault.reveal(owner, id).password()).isEqualTo(secret));
    assertRestoresInto(receiver, exportAll(owner, secrets), secrets.values());
  }

  @Test
  void aRewrappedItemStillRevealsExportsAndRestores() {
    UUID fromLegacy = legacy("rewrap-legacy-Secret-1!");
    UUID fromItemV1 = itemV1("rewrap-itemv1-Secret-2@", false);
    rewrap(fromLegacy);
    rewrap(fromItemV1);
    for (UUID id : List.of(fromLegacy, fromItemV1)) {
      VaultItem row = items.findById(id).orElseThrow();
      assertThat(row.getEnvelopeBytes()[0]).isEqualTo((byte) 2);
      assertThat(row.getSealVersion()).isEqualTo((short) 2);
      // ADR-0035: item AAD v3 exactly when the metadata is sealed beside the password.
      assertThat(row.getAadVersion())
        .isEqualTo(row.getMetadataEnvelope() != null ? VaultItemAad.VERSION_ITEM_V3 : VaultItemAad.VERSION_ITEM_V2);
      assertThat(row.getGeneration()).isEqualTo(2);
    }
    Map<UUID, String> secrets = Map.of(fromLegacy, "rewrap-legacy-Secret-1!", fromItemV1, "rewrap-itemv1-Secret-2@");
    secrets.forEach((id, secret) -> assertThat(vault.reveal(owner, id).password()).isEqualTo(secret));
    assertRestoresInto(receiver, exportAll(owner, secrets), secrets.values());
  }

  @Test
  void aV2BodyReEncodedAsV1FailsAuthenticationInEveryRowKind() {
    for (Row kind : Row.values()) {
      UUID id = UUID.randomUUID();
      SealV2Envelope v2 = seal.sealV2(bytes("cross-Secret-1!"), key(), keys.getKeyId(), aad(kind, id));
      assertOpens(kind, id, v2.toBytes(), "cross-Secret-1!");
      byte[] swapped = new SealEnvelope(SealEnvelope.VERSION_V1, SealEnvelope.ALG_AES_256_GCM,
        keys.getKeyId().getBytes(StandardCharsets.UTF_8), v2.nonce(), v2.ciphertext(), v2.tag()).toBytes();
      // Well-formed v1: it parses, so only authentication can refuse it.
      assertThat(SealEnvelope.fromBytes(swapped).version()).isEqualTo(SealEnvelope.VERSION_V1);
      assertRefused(kind, save(id, swapped, kind));
    }
  }

  @Test
  void aV1BodyReEncodedAsV2FailsAuthenticationInEveryRowKind() {
    for (Row kind : Row.values()) {
      UUID id = UUID.randomUUID();
      SealEnvelope v1 = seal.seal(bytes("cross-Secret-2@"), key(), keys.getKeyId(), aad(kind, id));
      assertOpens(kind, id, v1.toBytes(), "cross-Secret-2@");
      byte[] keyId = keys.getKeyId().getBytes(StandardCharsets.UTF_8);
      byte[] swapped = ByteBuffer
        .allocate(7 + keyId.length + v1.nonce().length + v1.ciphertext().length + v1.tag().length)
        .put(SealV2Envelope.VERSION_V2).putShort((short) SealV2Envelope.SUITE_AES_256_GCM).put((byte) 0)
        .put((byte) keyId.length).put(keyId).putShort((short) 0).put(v1.nonce()).put(v1.ciphertext()).put(v1.tag())
        .array();
      // Well-formed v2: it parses, so only authentication can refuse it.
      assertThat(SealV2Envelope.fromBytes(swapped).keyId()).isEqualTo(keys.getKeyId());
      assertRefused(kind, save(id, swapped, kind));
    }
  }

  /** The three AADs a stored row can be sealed under. */
  private enum Row {
    LEGACY, ITEM_V1, ITEM_V2
  }

  /** Positive control: the unswapped envelope, stored the same way under the same ID, opens. */
  private void assertOpens(Row kind, UUID id, byte[] envelope, String secret) {
    save(id, envelope, kind);
    assertThat(vault.reveal(owner, id).password()).as(kind.name()).isEqualTo(secret);
    items.deleteById(id);
  }

  private void assertRefused(Row kind, UUID id) {
    VaultItem stored = items.findById(id).orElseThrow();
    byte[] before = stored.getEnvelopeBytes().clone();
    Integer aadVersion = stored.getAadVersion();
    assertAuthenticationFailure(kind, before, () -> vault.reveal(owner, id));
    if (writerSealVersion() == 2 && (kind != Row.ITEM_V2 || before[0] != 2)) {
      // Pending for the migration (which runs only with the v2 writer): it fails on the row.
      assertAuthenticationFailure(kind, before, () -> migrator.migrate(id));
    } else if (writerSealVersion() == 2) {
      // Already Seal v2 on item AAD v2: the migration does not open it, and only records it as current.
      assertThat(migrator.migrate(id)).as(kind.name()).isEqualTo(VaultSealMigrator.Outcome.ALREADY_CURRENT);
    }
    VaultItem after = items.findById(id).orElseThrow();
    assertThat(after.getEnvelopeBytes()).as(kind.name()).isEqualTo(before);
    assertThat(after.getAadVersion()).as(kind.name()).isEqualTo(aadVersion);
    assertThat(after.getGeneration()).as(kind.name()).isEqualTo(1);
    items.deleteById(id);
  }

  /** Refused by authentication (the GCM tag), not by parsing, a format floor or a policy check. */
  private static void assertAuthenticationFailure(Row kind, byte[] envelope, ThrowingCallable action) {
    if (envelope[0] == 2)
      assertThatThrownBy(action).as(kind.name()).isInstanceOf(SealAuthenticationException.class);
    else
      assertThatThrownBy(action).as(kind.name()).isExactlyInstanceOf(IllegalArgumentException.class)
        .hasMessageStartingWith("open failed");
  }

  private String exportAll(UserAccount from, Map<UUID, String> secrets) {
    var selection = new VaultExportSelection(VaultExportSelection.Scope.ALL, List.of());
    JsonNode payload = exports.preparePayloadForVerifiedUser(from, selection,
      exports.preview(from, selection).snapshot());
    List<String> exported = payload.path("items").valueStream().map(item -> item.path("password").asText()).toList();
    assertThat(exported).containsExactlyInAnyOrderElementsOf(secrets.values());
    return Base64.getEncoder().encodeToString(backups.encrypt((ObjectNode) payload, PHRASE.toCharArray()));
  }

  private void assertRestoresInto(UserAccount to, String encoded, Collection<String> expected) {
    byte[] file = Base64.getDecoder().decode(encoded);
    var preview = restore.preview(to.getId(), file, PHRASE.toCharArray());
    assertThat(preview.itemCount()).isEqualTo(expected.size());
    assertThat(restore.restore(to.getId(), file, PHRASE.toCharArray(), preview.snapshot()).restoredCount())
      .isEqualTo(expected.size());
    List<VaultItem> restored = items.findByUserIdOrderByUpdatedAtDesc(to.getId());
    assertThat(restored).hasSize(expected.size()).allSatisfy(row -> {
      // Export and restore go through the plaintext, so the receiving writer seals each restored item.
      assertThat(row.getEnvelopeBytes()[0]).isEqualTo((byte) writerSealVersion());
      assertThat(row.getSealVersion()).isEqualTo((short) writerSealVersion());
      // ADR-0035: with the keyring off, either writer seals the metadata (always Seal v2) under the environment key,
      // and the password is on item AAD v3 in the writer's own Seal format.
      assertThat(row.getAadVersion()).isEqualTo(VaultItemAad.VERSION_ITEM_V3);
      assertThat(row.getMetadataEnvelope()).isNotNull();
      assertThat(row.getMetadataEnvelope()[0]).isEqualTo((byte) 2);
      assertThat(row.getLabel()).isNotNull();
      assertThat(row.getGeneration()).isEqualTo(1);
    });
    assertThat(restored.stream().map(row -> vault.reveal(to, row.getId()).password()).toList())
      .containsExactlyInAnyOrderElementsOf(expected);
  }

  private List<Byte> formats(Collection<UUID> ids) {
    return ids.stream().map(id -> items.findById(id).orElseThrow().getEnvelopeBytes()[0]).toList();
  }

  private UserAccount register() {
    return auth
      .requireUser("Bearer " + accounts.register("mixed-" + UUID.randomUUID() + "@example.invalid", ACCOUNT).token());
  }

  private byte[] key() {
    return HexFormat.of().parseHex(keys.getKeyHex());
  }

  private static byte[] bytes(String secret) {
    return secret.getBytes(StandardCharsets.UTF_8);
  }

  private String policy() {
    return policies.effective(owner).id();
  }

  private byte[] aad(Row kind, UUID id) {
    return switch (kind) {
      case LEGACY -> bytes(LEGACY_POLICY);
      case ITEM_V1 -> VaultItemAad.itemV1(owner.getId(), id, policy());
      case ITEM_V2 -> VaultItemAad.itemV2(owner.getId(), id, policy(), 1);
    };
  }

  private UUID legacy(String secret) {
    UUID id = UUID.randomUUID();
    return save(id, seal.seal(bytes(secret), key(), keys.getKeyId(), aad(Row.LEGACY, id)).toBytes(), Row.LEGACY);
  }

  private UUID itemV1(String secret, boolean v2) {
    UUID id = UUID.randomUUID();
    byte[] aad = aad(Row.ITEM_V1, id);
    return save(id,
      v2
        ? seal.sealV2(bytes(secret), key(), keys.getKeyId(), aad).toBytes()
        : seal.seal(bytes(secret), key(), keys.getKeyId(), aad).toBytes(),
      Row.ITEM_V1);
  }

  /** A row already on its target: Seal v2 with item AAD v2 for generation 1. */
  private UUID current(String secret) {
    UUID id = UUID.randomUUID();
    return save(id, seal.sealV2(bytes(secret), key(), keys.getKeyId(), aad(Row.ITEM_V2, id)).toBytes(), Row.ITEM_V2);
  }

  private UUID save(UUID id, byte[] envelope, Row kind) {
    Instant now = Instant.now();
    String policy = kind == Row.LEGACY ? LEGACY_POLICY : policy();
    Integer aadVersion = switch (kind) {
      case LEGACY -> null;
      case ITEM_V1 -> VaultItemAad.VERSION_ITEM_V1;
      case ITEM_V2 -> VaultItemAad.VERSION_ITEM_V2;
    };
    items.save(new VaultItem(id, owner.getId(), "Synthetic " + id, null, null, envelope, policy, aadVersion, null, now,
      14, now, now));
    return id;
  }
}
