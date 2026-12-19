package dev.keynest.manager.vault;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.vault.export.EncryptedVaultBackup;
import dev.keynest.manager.vault.export.PortableVaultFormat;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR-0031 §6: backups name the kind of non-login items only, restore checks each row against its kind and recounts the
 * recovery codes, a For link follows its login into the receiving Vault, and a login-only backup looks as it did before.
 */
@SpringBootTest(properties = "keynest.rate-limit.enabled=false")
class VaultCredentialKindsRestoreIntegrationTest {
  private static final String ACCOUNT = "Synthetic master passphrase!42";
  private static final String PHRASE = "Synthetic portable file passphrase";
  private static final String TOKEN = "ghp_SyntheticToken1234567890abcdEFGH";
  private static final String KEY = "JBSWY3DPEHPK3PXP";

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

  @Test
  void kindsCodesAndLinksSurviveABackupAndRestore() {
    UserAccount source = owner();
    UserAccount receiver = owner();
    UUID login = vault.create(source, request("Site", "https://site.example", null, null, true, null)).id();
    vault.create(source, request("Token", null, TOKEN, "api-token", false, null));
    vault.create(source, request("Key", null, KEY, "authenticator-key", false, login.toString()));
    vault.create(source, request("Codes", null, "aaaa-1111\nbbbb-2222", "recovery-codes", false, login.toString()));

    ObjectNode payload = payload(source);
    for (var row : payload.get("items")) {
      if (row.get("label").textValue().equals("Site"))
        assertThat(row.has("kind")).isFalse();
      else
        assertThat(row.get("kind").isTextual()).isTrue();
    }
    restoreAll(receiver, payload);

    List<VaultItem> restored = items.findByUserIdOrderByUpdatedAtDesc(receiver.getId());
    assertThat(restored).hasSize(4);
    VaultItem site = only(restored, "Site");
    assertThat(site.getKind()).isEqualTo("login");
    assertThat(only(restored, "Token").getKind()).isEqualTo("api-token");
    assertThat(only(restored, "Token").getPolicyId()).isEqualTo("keynest.kind.api-token.v1");
    assertThat(only(restored, "Key").getForItem()).isEqualTo(site.getId());
    assertThat(only(restored, "Codes").getCodesLeft()).isEqualTo(2);
    assertThat(only(restored, "Codes").getForItem()).isEqualTo(site.getId());
    assertThat(vault.reveal(receiver, only(restored, "Token").getId()).password()).isEqualTo(TOKEN);
  }

  @Test
  void aLoginOnlyBackupNamesNoKindAndPassesTheResearchFormats() {
    UserAccount source = owner();
    vault.create(source, request("Site", "https://site.example", null, null, true, null));
    ObjectNode payload = payload(source);
    assertThat(payload.get("items").get(0).has("kind")).isFalse();
    assertThat(payload.get("items").get(0).has("codesLeft")).isFalse();
    assertThat(PortableVaultFormat.bitwardenJson(payload)).isNotEmpty();

    vault.create(source, request("Token", null, TOKEN, "api-token", false, null));
    ObjectNode withToken = payload(source);
    assertThatThrownBy(() -> PortableVaultFormat.bitwardenJson(withToken)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void restoreRefusesRowsWhoseKindPolicyOrSecretDisagree() {
    UserAccount source = owner();
    UserAccount receiver = owner();
    vault.create(source, request("Codes", null, "aaaa-1111\nbbbb-2222", "recovery-codes", false, null));
    ObjectNode good = payload(source);

    ObjectNode loginWithKindPolicy = good.deepCopy();
    ((ObjectNode) loginWithKindPolicy.get("items").get(0)).remove(List.of("kind", "codesLeft"));
    assertInvalid(receiver, loginWithKindPolicy);

    ObjectNode wrongPolicy = good.deepCopy();
    ((ObjectNode) wrongPolicy.get("items").get(0)).put("policyId", "keynest.kind.api-token.v1");
    assertInvalid(receiver, wrongPolicy);

    ObjectNode badSecret = good.deepCopy();
    ((ObjectNode) badSecret.get("items").get(0)).put("password", "dup-code\nDUP-CODE");
    assertInvalid(receiver, badSecret);

    // A count in the file is not trusted: restore recounts the list.
    ObjectNode wrongCount = good.deepCopy();
    ((ObjectNode) wrongCount.get("items").get(0)).put("codesLeft", 40);
    restoreAll(receiver, wrongCount);
    assertThat(items.findByUserIdOrderByUpdatedAtDesc(receiver.getId()).getFirst().getCodesLeft()).isEqualTo(2);
    assertThat(items.findByUserIdOrderByUpdatedAtDesc(receiver.getId())).hasSize(1);
  }

  @Test
  void aLinkToALoginNotInTheFileIsDropped() {
    UserAccount source = owner();
    UserAccount receiver = owner();
    UUID login = vault.create(source, request("Site", "https://site.example", null, null, true, null)).id();
    UUID key = vault.create(source, request("Key", null, KEY, "authenticator-key", false, login.toString())).id();
    var selection = new VaultExportSelection(VaultExportSelection.Scope.SELECTED, List.of(key));
    ObjectNode payload = exports.preparePayloadForVerifiedUser(source, selection,
      exports.preview(source, selection).snapshot());
    assertThat(((ArrayNode) payload.get("items")).get(0).get("forItem").textValue()).isEqualTo(login.toString());
    restoreAll(receiver, payload);
    assertThat(items.findByUserIdOrderByUpdatedAtDesc(receiver.getId()).getFirst().getForItem()).isNull();
  }

  private void restoreAll(UserAccount receiver, ObjectNode payload) {
    byte[] file = backups.encrypt(payload, PHRASE.toCharArray());
    var preview = restore.preview(receiver.getId(), file, PHRASE.toCharArray());
    restore.restore(receiver.getId(), file, PHRASE.toCharArray(), preview.snapshot());
  }

  private void assertInvalid(UserAccount receiver, ObjectNode payload) {
    byte[] file = backups.encrypt(payload, PHRASE.toCharArray());
    assertThatThrownBy(() -> restore.preview(receiver.getId(), file, PHRASE.toCharArray()))
      .isInstanceOfSatisfying(VaultRestoreFailure.class,
        failure -> assertThat(failure.code()).isEqualTo(VaultRestoreFailure.Code.RESTORE_INVALID_FILE))
      .hasNoCause();
  }

  private static VaultItem only(List<VaultItem> rows, String label) {
    return rows.stream().filter(row -> row.getLabel().equals(label)).findFirst().orElseThrow();
  }

  private ObjectNode payload(UserAccount source) {
    var selection = new VaultExportSelection(VaultExportSelection.Scope.ALL, List.of());
    return exports.preparePayloadForVerifiedUser(source, selection, exports.preview(source, selection).snapshot());
  }

  private static VaultService.CreateVaultItemRequest request(String label, String url, String secret, String kind,
    boolean generate, String forItem) {
    return new VaultService.CreateVaultItemRequest(label, url, null, secret, generate, null, null, 14, null, kind,
      forItem);
  }

  private UserAccount owner() {
    return auth.requireUser(
      "Bearer " + accounts.register("kinds-restore-" + UUID.randomUUID() + "@example.invalid", ACCOUNT).token());
  }
}
