package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.policy.ItemRulesText;
import dev.keynest.manager.vault.export.EncryptedVaultBackup;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * ADR-0032 §5: an item's own rules travel in the backup only while in force, restore keeps them with their policy ID,
 * and refuses a row whose rules and policy ID disagree, a policy ID that names rules the row does not carry, and rules
 * on any kind but a website password.
 */
@SpringBootTest(properties = "keynest.rate-limit.enabled=false")
class VaultItemRulesRestoreIntegrationTest {
  /** Whether items are written with sealed metadata (ADR-0035); the plain-again mode runs these tests too. */
  boolean sealed() {
    return true;
  }

  private static final String ACCOUNT = "Synthetic master passphrase!42";
  private static final String PHRASE = "Synthetic portable file passphrase";
  private static final String RULES = "minlength: 8; maxlength: 12; required: lower; required: digit; allowed: ascii-printable;";
  private static final String SHORT = "Kq7#Zt9!mW2$";

  @Autowired
  dev.keynest.manager.testing.TestAccounts accounts;
  @Autowired
  AuthService auth;
  @Autowired
  VaultService vault;
  @Autowired
  VaultRestoreService restore;
  @Autowired
  VaultExportSnapshots exports;
  @Autowired
  VaultItemRepository items;
  @Autowired
  EncryptedVaultBackup backups;
  @Autowired
  org.springframework.jdbc.core.JdbcTemplate jdbc;

  @Test
  void anItemsOwnRulesSurviveABackupAndRestore() {
    UserAccount source = owner();
    UserAccount receiver = owner();
    vault.create(source, request("Shop", SHORT, RULES));
    vault.create(source, request("Plain", "Kq7#Zt9!mW2$Hn4@Vb8%", null));

    ObjectNode payload = payload(source);
    for (var row : payload.get("items")) {
      if (row.get("label").textValue().equals("Shop")) {
        assertThat(row.get("itemRules").textValue()).isEqualTo(RULES);
        assertThat(row.get("policyId").textValue()).isEqualTo(ItemRulesText.policyId(RULES));
      } else {
        assertThat(row.has("itemRules")).isFalse();
      }
    }
    restoreAll(receiver, payload);
    VaultItem shop = items.findByUserIdOrderByUpdatedAtDesc(receiver.getId()).stream()
      .filter(row -> row.getLabel().equals("Shop")).findFirst().orElseThrow();
    assertThat(shop.getItemRules()).isEqualTo(RULES);
    assertThat(shop.getPolicyId()).isEqualTo(ItemRulesText.policyId(RULES));
    assertThat(vault.get(receiver, shop.getId()).itemRules()).isEqualTo(RULES);
    assertThat(vault.reveal(receiver, shop.getId()).password()).isEqualTo(SHORT);
  }

  @Test
  void restoreRefusesRulesThatDisagreeWithThePolicyIdOrTheKind() {
    UserAccount source = owner();
    UserAccount receiver = owner();
    vault.create(source, request("Shop", SHORT, RULES));
    ObjectNode good = payload(source);

    ObjectNode edited = good.deepCopy();
    ((ObjectNode) edited.get("items").get(0)).put("itemRules", "minlength: 1; maxlength: 12;");
    assertInvalid(receiver, edited);

    ObjectNode padded = good.deepCopy();
    ((ObjectNode) padded.get("items").get(0)).put("itemRules", RULES + " ");
    assertInvalid(receiver, padded);

    ObjectNode onAToken = good.deepCopy();
    ((ObjectNode) onAToken.get("items").get(0)).put("kind", "api-token").put("policyId", "keynest.kind.api-token.v1")
      .put("password", "ghp_SyntheticToken1234567890abcdEFGH");
    assertInvalid(receiver, onAToken);

    String malformed = "minlength 8";
    ObjectNode unparsable = good.deepCopy();
    ((ObjectNode) unparsable.get("items").get(0)).put("itemRules", malformed).put("policyId",
      ItemRulesText.policyId(malformed));
    assertInvalid(receiver, unparsable);
    assertThat(items.findByUserIdOrderByUpdatedAtDesc(receiver.getId())).isEmpty();
  }

  @Test
  void aRowExportedWhileItsRulesWereUnavailableRestoresAsUnavailable() {
    UserAccount source = owner();
    UserAccount receiver = owner();
    vault.create(source, request("Shop", SHORT, RULES));
    // The file an export writes for an item whose stored string no longer matched: the policy ID, but no rules.
    ObjectNode payload = payload(source);
    ((ObjectNode) payload.get("items").get(0)).remove("itemRules");
    restoreAll(receiver, payload);
    VaultItem shop = items.findByUserIdOrderByUpdatedAtDesc(receiver.getId()).getFirst();
    assertThat(shop.getItemRules()).isNull();
    assertThat(shop.getPolicyId()).isEqualTo(ItemRulesText.policyId(RULES));
    assertThat(vault.get(receiver, shop.getId()).itemRulesUnavailable()).isTrue();
    assertThat(vault.reveal(receiver, shop.getId()).password()).isEqualTo(SHORT);
  }

  @Test
  void anItemEditedInTheDatabaseIsExportedAndRestoredAsUnavailable() {
    UserAccount source = owner();
    UserAccount receiver = owner();
    UUID id = vault.create(source, request("Shop", SHORT, RULES)).id();
    jdbc.update("UPDATE vault_items SET item_rules = ? WHERE id = ?", "minlength: 1; maxlength: 12;", id);
    if (sealed()) {
      // ADR-0035: a sealed row keeps no detail in the clear, so one written there makes the item unreadable, and an
      // export refuses it rather than copying an item it cannot vouch for.
      assertThatThrownBy(() -> payload(source)).isInstanceOf(VaultExportFailure.class)
        .hasMessage("EXPORT_DATA_UNAVAILABLE");
      return;
    }
    ObjectNode payload = payload(source);
    assertThat(payload.get("items").get(0).has("itemRules")).isFalse();
    restoreAll(receiver, payload);
    VaultItem shop = items.findByUserIdOrderByUpdatedAtDesc(receiver.getId()).getFirst();
    assertThat(shop.getItemRules()).isNull();
    assertThat(vault.get(receiver, shop.getId()).itemRulesUnavailable()).isTrue();
  }

  /**
   * The rollback plan: a backup made for a release from before items' own rules holds only the fields that release's
   * schema knows, keeps each item's password and policy ID, and comes back on this release with the rules unavailable.
   */
  @Test
  void aBackupForAnOlderReleaseLeavesTheRulesOutAndRestoresAsUnavailable() {
    UserAccount source = owner();
    UserAccount receiver = owner();
    vault.create(source, request("Shop", SHORT, RULES));
    vault.create(source, request("Plain", "Kq7#Zt9!mW2$Hn4@Vb8%", null));
    var all = new VaultExportSelection(VaultExportSelection.Scope.ALL, List.of());
    var older = new VaultExportSelection(VaultExportSelection.Scope.ALL, List.of(), true);
    var preview = exports.preview(source, older);
    assertThat(preview.itemsWithOwnRules()).isEqualTo(1);
    assertThat(preview.withoutItemRules()).isTrue();
    // The choice is part of the reviewed snapshot: a preview for one cannot download the other.
    assertThat(preview.snapshot()).isNotEqualTo(exports.preview(source, all).snapshot());
    assertThatThrownBy(() -> exports.preparePayloadForVerifiedUser(source, all, preview.snapshot()))
      .isInstanceOf(VaultExportFailure.class);

    ObjectNode payload = exports.preparePayloadForVerifiedUser(source, older, preview.snapshot());
    // The item fields of vault-export-v1.schema.json before ADR-0032, which refuses any other (8701d0b).
    java.util.Set<String> before = java.util.Set.of("id", "label", "url", "username", "password", "policyId",
      "expiresAt", "lastRotatedAt", "notifyBeforeDays", "createdAt", "updatedAt", "kind", "forItem", "codesLeft");
    for (var row : payload.get("items"))
      row.fieldNames().forEachRemaining(field -> assertThat(before).contains(field));

    restoreAll(receiver, payload);
    VaultItem shop = items.findByUserIdOrderByUpdatedAtDesc(receiver.getId()).stream()
      .filter(row -> row.getLabel().equals("Shop")).findFirst().orElseThrow();
    assertThat(shop.getPolicyId()).isEqualTo(ItemRulesText.policyId(RULES));
    assertThat(vault.get(receiver, shop.getId()).itemRulesUnavailable()).isTrue();
    assertThat(vault.reveal(receiver, shop.getId()).password()).isEqualTo(SHORT);
  }

  private void restoreAll(UserAccount receiver, ObjectNode payload) {
    byte[] file = backups.encrypt(payload, PHRASE.toCharArray());
    var preview = restore.preview(receiver.getId(), file, PHRASE.toCharArray());
    restore.restore(receiver.getId(), file, PHRASE.toCharArray(), preview.snapshot());
  }

  private void assertInvalid(UserAccount receiver, ObjectNode payload) {
    byte[] file = backups.encrypt(payload, PHRASE.toCharArray());
    assertThatThrownBy(() -> {
      var preview = restore.preview(receiver.getId(), file, PHRASE.toCharArray());
      restore.restore(receiver.getId(), file, PHRASE.toCharArray(), preview.snapshot());
    }).isInstanceOfSatisfying(VaultRestoreFailure.class,
      failure -> assertThat(failure.code()).isEqualTo(VaultRestoreFailure.Code.RESTORE_INVALID_FILE));
  }

  private ObjectNode payload(UserAccount source) {
    var selection = new VaultExportSelection(VaultExportSelection.Scope.ALL, List.of());
    return exports.preparePayloadForVerifiedUser(source, selection, exports.preview(source, selection).snapshot());
  }

  private static VaultService.CreateVaultItemRequest request(String label, String password, String itemRules) {
    return new VaultService.CreateVaultItemRequest(label, "https://unlisted-example.org", null, password, false, null,
      null, 14, null, null, null, itemRules);
  }

  private UserAccount owner() {
    return auth.requireUser(
      "Bearer " + accounts.register("item-rules-restore-" + UUID.randomUUID() + "@example.invalid", ACCOUNT).token());
  }
}
