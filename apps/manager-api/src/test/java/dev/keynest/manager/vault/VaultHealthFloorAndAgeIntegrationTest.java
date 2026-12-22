package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThat;

import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.testing.TestAccounts;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * ADR-0028: a row below the AAD floor is listed as unchecked with the read path's refusal, never guessed at; the age
 * finding falls back to {@code created_at} and is information only. Same settings as the item AAD v2 test, so the
 * keyring and the anchor stay off and a database writer's changes reach the read path itself.
 */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.keyring.enabled=false",
  "keynest.vault.seal-format=v2", "keynest.vault.seal-floor=v2", "keynest.vault.aad-floor=v2",
  "spring.datasource.url=jdbc:h2:mem:item-aad-v2;MODE=PostgreSQL;DB_CLOSE_DELAY=-1"})
class VaultHealthFloorAndAgeIntegrationTest {
  @Autowired
  TestAccounts accounts;
  @Autowired
  AuthService auth;
  @Autowired
  VaultService vault;
  @Autowired
  VaultHealthService health;
  @Autowired
  JdbcTemplate jdbc;
  private UserAccount owner;

  @BeforeEach
  void owner() {
    owner = auth.requireUser("Bearer " + accounts
      .register("health-floor-" + UUID.randomUUID() + "@example.invalid", "Synthetic master passphrase!42").token());
  }

  @AfterEach
  void removeRows() {
    // The item AAD v2 test counts rows below the floor in this shared database; leave none behind.
    jdbc.update("delete from vault_items where user_id = ?", owner.getId());
  }

  private UUID create(String label) {
    return vault.create(owner, new VaultService.CreateVaultItemRequest(label, null, null, null, true, null, null, 14))
      .id();
  }

  @Test
  void aRowBelowTheAadFloorIsUncheckedAndAgeIsInformationOnly() {
    UUID refused = create("Below the floor");
    UUID old = create("Old");
    UUID oldCreated = create("Old by creation");
    UUID fresh = create("Fresh");
    jdbc.update("update vault_items set aad_version = 1 where id = ?", refused);
    Instant longAgo = Instant.now().minus(VaultHealthService.AGE_DAYS + 5, ChronoUnit.DAYS);
    jdbc.update("update vault_items set last_rotated_at = ? where id = ?", Timestamp.from(longAgo), old);
    jdbc.update("update vault_items set last_rotated_at = null, created_at = ? where id = ?", Timestamp.from(longAgo),
      oldCreated);

    VaultHealthService.Report report = health.check(owner);

    assertThat(report.unchecked()).singleElement().satisfies(item -> {
      assertThat(item.id()).isEqualTo(refused);
      // ADR-0035: a sealed row's metadata opens only on item AAD v3, so a row moved below it shows no label.
      assertThat(item.label()).isNull();
      assertThat(item.reason()).isEqualTo(VaultHealthService.UncheckedReason.VAULT_ITEM_UNREADABLE);
    });
    assertThat(report.checkedCount()).isEqualTo(3);
    assertThat(report.notChangedInOverAYear()).extracting(VaultHealthService.DateFinding::id)
      .containsExactlyInAnyOrder(old, oldCreated).doesNotContain(fresh);
    // Age alone never needs attention (D24 question 2), and a refused row is not counted either.
    assertThat(report.attentionCount()).isZero();
    assertThat(report.failsCurrentRules()).isEmpty();
    assertThat(report.reused()).isEmpty();
  }
}
