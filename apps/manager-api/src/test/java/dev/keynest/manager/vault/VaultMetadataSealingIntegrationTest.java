package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.keyring.VaultKeys;
import dev.keynest.manager.testing.TestAccounts;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * ADR-0035 build step 1 with the keyring on and the rollback anchor off, so the sealed metadata answers for itself: a new
 * item keeps no detail in the clear, a database writer cannot edit or move an item's sealed details or put back an
 * older generation of them, an edited plain policy family is refused, search, duplicates and the floors work on sealed
 * rows, and a retiring data key stays while a metadata envelope still names it.
 */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.vault.anchor.enabled=false"})
class VaultMetadataSealingIntegrationTest {
  private static final String SECRET = "aB2#peachC3$deF4%";
  private static final String OTHER = "aB2#mangoC3$deF4%";
  @Autowired
  private VaultBatchDeleteService batchDelete;

  @Autowired
  TestAccounts accounts;
  @Autowired
  AuthService auth;
  @Autowired
  VaultService vault;
  @Autowired
  VaultQueryService queries;
  @Autowired
  VaultItemRepository items;
  @Autowired
  VaultSealMigrator migrator;
  @Autowired
  JdbcTemplate jdbc;
  private UserAccount owner;

  @BeforeEach
  void owner() {
    owner = auth.requireUser("Bearer " + accounts
      .register("metadata-" + UUID.randomUUID() + "@example.invalid", "Synthetic master passphrase!42").token());
  }

  /** {@code secret} {@code null} has Keynest generate one under the item's rules. */
  private UUID create(String label, String url, String username, String secret) {
    return vault.create(owner,
      new VaultService.CreateVaultItemRequest(label, url, username, secret, secret == null, null, null, 14)).id();
  }

  private Map<String, Object> row(UUID id) {
    return jdbc.queryForMap("SELECT label, url, username, item_rules, policy_id, aad_version, metadata_envelope, "
      + "generation FROM vault_items WHERE id = ?", id);
  }

  private byte[] metadataEnvelope(UUID id) {
    return (byte[]) row(id).get("metadata_envelope");
  }

  private void assertUnreadable(UUID id) {
    assertThat(vault.get(owner, id).unavailableReason()).isEqualTo(VaultService.VaultItemView.METADATA_UNREADABLE);
    assertThat(vault.get(owner, id).label()).isNull();
    assertThatThrownBy(() -> vault.reveal(owner, id)).isInstanceOf(VaultItemMetadataUnreadable.class);
    assertThat(vault.list(owner)).filteredOn(view -> view.id().equals(id)).singleElement().satisfies(
      view -> assertThat(view.unavailableReason()).isEqualTo(VaultService.VaultItemView.METADATA_UNREADABLE));
  }

  @Test
  void aNewItemKeepsNoDetailInTheClearAndStillReadsAndReveals() {
    UUID id = create("Chase checking", "https://login.chase.example", "j.smith@example.test", SECRET);
    Map<String, Object> stored = row(id);
    assertThat(stored.get("label")).isNull();
    assertThat(stored.get("url")).isNull();
    assertThat(stored.get("username")).isNull();
    assertThat(stored.get("item_rules")).isNull();
    assertThat(stored.get("policy_id")).isEqualTo("keynest.default.v1");
    assertThat(stored.get("aad_version")).isEqualTo(VaultItemAad.VERSION_ITEM_V3);
    byte[] metadata = metadataEnvelope(id);
    assertThat(metadata).isNotNull();
    // Sealed under the owner's data key, as the password is.
    assertThat(VaultKeys.dataKeyIdOf(metadata)).isPresent();
    assertThat(new String(metadata, java.nio.charset.StandardCharsets.ISO_8859_1)).doesNotContain("chase")
      .doesNotContain("smith");

    VaultService.VaultItemView view = vault.get(owner, id);
    assertThat(view.label()).isEqualTo("Chase checking");
    assertThat(view.url()).isEqualTo("https://login.chase.example");
    assertThat(view.username()).isEqualTo("j.smith@example.test");
    assertThat(vault.reveal(owner, id).password()).isEqualTo(SECRET);
  }

  @Test
  void anEditedMetadataEnvelopeIsRefused() {
    UUID id = create("Mail", "https://mail.example", "me", SECRET);
    byte[] changed = metadataEnvelope(id).clone();
    changed[changed.length - 1] ^= 1;
    jdbc.update("UPDATE vault_items SET metadata_envelope = ? WHERE id = ?", changed, id);
    assertUnreadable(id);
    // The owner can still delete it, and delete it for good.
    vault.delete(owner, id);
    assertThat(items.findById(id).orElseThrow().isDeleted()).isTrue();
    batchDelete.deletePermanently(owner.getId(), List.of(id), () -> {
    });
    assertThat(items.findById(id)).isEmpty();
  }

  @Test
  void aMetadataEnvelopeMovedToAnotherItemIsRefused() {
    UUID source = create("Bank", "https://bank.example", "me", SECRET);
    UUID target = create("Shop", "https://shop.example", "me", OTHER);
    jdbc.update("UPDATE vault_items SET metadata_envelope = ? WHERE id = ?", metadataEnvelope(source), target);
    assertUnreadable(target);
    assertThat(vault.get(owner, source).label()).isEqualTo("Bank");
  }

  @Test
  void anOlderGenerationOfTheMetadataIsRefused() {
    UUID id = create("Old name", "https://site.example", "me", SECRET);
    byte[] older = metadataEnvelope(id);
    vault.update(owner, id, new VaultService.UpdateVaultItemRequest("New name", null, null, null, null, null, null));
    assertThat(row(id).get("generation")).isEqualTo(2L);
    jdbc.update("UPDATE vault_items SET metadata_envelope = ? WHERE id = ?", older, id);
    assertUnreadable(id);
  }

  @Test
  void anEditedPlainPolicyFamilyIsRefused() {
    UUID id = create("Site", "https://site.example", "me", SECRET);
    jdbc.update("UPDATE vault_items SET policy_id = ? WHERE id = ?", PolicyFamilies.SITE, id);
    assertUnreadable(id);
  }

  @Test
  void aDetailWrittenBesideSealedMetadataIsRefused() {
    UUID id = create("Site", "https://site.example", "me", SECRET);
    jdbc.update("UPDATE vault_items SET label = ? WHERE id = ?", "Planted", id);
    assertUnreadable(id);
  }

  @Test
  void aPlainRowOnItemAadV3IsRefused() {
    UUID id = create("Site", "https://site.example", "me", SECRET);
    jdbc.update("UPDATE vault_items SET metadata_envelope = NULL, label = 'Planted' WHERE id = ?", id);
    assertUnreadable(id);
  }

  @Test
  void everyEditIsANewGenerationThatSealsTheDetailsAgain() {
    UUID id = create("Before", "https://before.example", "me", SECRET);
    byte[] first = metadataEnvelope(id);
    vault.update(owner, id,
      new VaultService.UpdateVaultItemRequest(null, "https://after.example", "you", null, null, null, null, null));
    assertThat(row(id).get("generation")).isEqualTo(2L);
    assertThat(metadataEnvelope(id)).isNotEqualTo(first);
    VaultService.VaultItemView view = vault.get(owner, id);
    assertThat(view.label()).isEqualTo("Before");
    assertThat(view.url()).isEqualTo("https://after.example");
    assertThat(view.username()).isEqualTo("you");
    assertThat(vault.reveal(owner, id).password()).isEqualTo(SECRET);
    assertThat(vault.reveal(owner, id).generation()).isEqualTo(2L);
  }

  @Test
  void searchAndSortRunOnTheSealedDetails() {
    create("Zeta", "https://zeta.example", "zeta-owner", null);
    create("alpha", "https://alpha.example", "alpha-owner", null);
    create("Émile", "https://emile.example", "emile-owner", null);
    UUID needle = create("Needle", "https://hay.example/needle", "needle-owner", null);
    var all = queries.search(owner, new VaultQueryService.SearchRequest(0, 10, null, null, null, null, null));
    assertThat(all.items()).extracting(VaultMetadata::label).containsExactly("alpha", "Émile", "Needle", "Zeta");
    var byUrl = queries.search(owner, new VaultQueryService.SearchRequest(0, 10, "NEEDLE", "url", null, null, null));
    assertThat(byUrl.items()).extracting(VaultMetadata::id).containsExactly(needle);
    assertThat(byUrl.totalMatches()).isEqualTo(1);
    var none = queries.search(owner, new VaultQueryService.SearchRequest(0, 10, "%", null, null, null, null));
    assertThat(none.totalMatches()).isZero();
  }

  /**
   * §4: the in-memory search finds what the database's {@code lower(...) LIKE '%query%'} found before, non-ASCII labels
   * included. The database decides each expected match here, on the same labels and queries.
   */
  @Test
  void theInMemorySearchMatchesWhatTheDatabaseMatched() {
    // İ is left to the PostgreSQL test: H2's lower() keeps Java's combining dot, PostgreSQL's does not.
    List<String> labels = List.of("Émile Zola", "émile", "Straße", "STRASSE", "istanbul", "Ölçek", "ÇAĞRI", "Ünïcödé",
      "東京 Bank", "100% sure", "under_score");
    Map<String, UUID> created = new java.util.LinkedHashMap<>();
    int index = 0;
    for (String label : labels)
      created.put(label, create(label, "https://x" + index + ".example", "user" + index++, null));
    for (String query : List.of("émile", "ÉMILE", "straße", "strasse", "istanbul", "öl", "çağ", "ÜNÏ", "東京", "%", "_",
      "e")) {
      String folded = query.strip().toLowerCase(java.util.Locale.ROOT);
      String pattern = "%" + folded.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
      List<UUID> expected = created.entrySet().stream()
        .filter(entry -> Boolean.TRUE
          .equals(jdbc.queryForObject("SELECT LOWER(?) LIKE ? ESCAPE '!'", Boolean.class, entry.getKey(), pattern)))
        .map(Map.Entry::getValue).sorted().toList();
      var found = queries.search(owner, new VaultQueryService.SearchRequest(0, 50, query, "label", null, null, null));
      assertThat(found.items().stream().map(VaultMetadata::id).sorted().toList()).as(query)
        .containsExactlyElementsOf(expected);
    }
  }

  @Test
  void theDuplicateCheckComparesSealedDetails() {
    create("First", "https://same.example", "me", SECRET);
    assertThatThrownBy(() -> create("Second", "https://same.example", "me", SECRET))
      .isInstanceOf(VaultService.DuplicateItem.class);
    // Another username is no duplicate.
    create("Third", "https://same.example", "someone else", SECRET);
  }

  @Test
  void theSealAndItemAadFloorsCountItemAadV3AsCurrent() {
    create("Counted", "https://counted.example", "me", SECRET);
    assertThat(items.countSealFloorPending()).isZero();
    assertThat(items.countAadFloorPending()).isZero();
    assertThat(items.countSealMigrationPending()).isZero();
    assertThat(VaultService.needsSealMigration(items.findById(create("More", null, null, OTHER)).orElseThrow()))
      .isFalse();
  }

  @Test
  void aRetiringDataKeyStaysWhileAMetadataEnvelopeNamesIt() {
    UUID kept = create("On the old key", "https://old.example", "me", SECRET);
    String oldKey = VaultKeys.dataKeyIdOf(metadataEnvelope(kept)).orElseThrow();
    // Retire the active key, as the encryption threshold or a rotation does; the next write uses a new key.
    jdbc.update("UPDATE user_data_keys SET state = 'retiring', active_user_id = NULL WHERE active_user_id = ?",
      owner.getId());
    UUID moved = create("On the new key", "https://new.example", "me", OTHER);
    byte[] newPassword = (byte[]) jdbc.queryForObject("SELECT envelope_bytes FROM vault_items WHERE id = ?",
      byte[].class, moved);
    assertThat(VaultKeys.dataKeyIdOf(newPassword)).isPresent().get().isNotEqualTo(oldKey);
    // A row whose password names the new key while its metadata still names the old one.
    jdbc.update("UPDATE vault_items SET envelope_bytes = ? WHERE id = ?", newPassword, kept);

    assertThat(vault.needsDataKeyReseal(items.findById(kept).orElseThrow())).isTrue();
    VaultSealMigrator.RetiringKeys first = migrator.deleteUnusedRetiringDataKeys(owner.getId(), Set.of());
    VaultSealMigrator.RetiringKeys second = migrator.deleteUnusedRetiringDataKeys(owner.getId(), Set.of(oldKey));
    assertThat(first.unused()).doesNotContain(oldKey);
    assertThat(second.deleted()).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM user_data_keys WHERE data_key_id = ?", Long.class, oldKey))
      .isEqualTo(1L);

    // Once nothing names it, it goes on the pass after the one that found it unused.
    jdbc.update("UPDATE vault_items SET metadata_envelope = ? WHERE id = ?", metadataEnvelope(moved), kept);
    assertThat(migrator.deleteUnusedRetiringDataKeys(owner.getId(), Set.of()).unused()).contains(oldKey);
    assertThat(migrator.deleteUnusedRetiringDataKeys(owner.getId(), Set.of(oldKey)).deleted()).isEqualTo(1);
  }

  @Test
  void deletingALoginClearsTheLinksToIt() {
    UUID login = create("Login", "https://login.example", "me", SECRET);
    UUID codes = vault.create(owner, new VaultService.CreateVaultItemRequest("Codes", null, null,
      "aaaa-1111\nbbbb-2222", false, null, null, 14, null, "recovery-codes", login.toString())).id();
    // ADR-0036 §2: in Recently deleted the login keeps its links, flagged; deleting it for good clears them.
    vault.delete(owner, login);
    assertThat(vault.get(owner, codes).forItem()).isEqualTo(login);
    assertThat(vault.get(owner, codes).forItemDeleted()).isTrue();
    batchDelete.deletePermanently(owner.getId(), List.of(login), () -> {
    });
    assertThat(vault.get(owner, codes).forItem()).isNull();
    assertThat(vault.get(owner, codes).label()).isEqualTo("Codes");
    assertThat(List.of(vault.reveal(owner, codes).password())).containsExactly("aaaa-1111\nbbbb-2222");
  }
}
