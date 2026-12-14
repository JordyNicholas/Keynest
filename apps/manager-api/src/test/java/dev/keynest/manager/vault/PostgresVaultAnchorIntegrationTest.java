package dev.keynest.manager.vault;

import dev.keynest.manager.anchor.AnchorItemState;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.auth.UserAccountRepository;
import dev.keynest.manager.keyring.KeyringRuntime;
import dev.keynest.manager.testing.TestAccounts;
import dev.keynest.manager.testing.TestStateDirectories;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR-0025 §2 on PostgreSQL: the state the anchor records from the entity equals the state read back from the committed
 * row, which reconciliation and the startup check compare. A difference here would refuse every start.
 */
@Testcontainers(disabledWithoutDocker = true)
@DirtiesContext
@SpringBootTest(properties = "keynest.vault.anchor.enabled=true")
class PostgresVaultAnchorIntegrationTest {

  @Container
  static final PostgreSQLContainer postgres = new PostgreSQLContainer(DockerImageName.parse("postgres:16-alpine"))
    .withDatabaseName("keynest_test").withUsername("keynest").withPassword("keynest_test");

  @DynamicPropertySource
  static void postgresProperties(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", postgres::getJdbcUrl);
    TestStateDirectories.register(registry);
    registry.add("spring.datasource.username", postgres::getUsername);
    registry.add("spring.datasource.password", postgres::getPassword);
    registry.add("spring.datasource.driver-class-name", () -> "org.postgresql.Driver");
    registry.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
    registry.add("spring.flyway.baseline-on-migrate", () -> "false");
  }

  @Autowired
  VaultService vault;
  @Autowired
  VaultItemRepository items;
  @Autowired
  UserAccountRepository users;
  @Autowired
  KeyringRuntime keyring;
  @Autowired
  JdbcTemplate jdbc;

  @Test
  void theRecordedStateEqualsTheCommittedRow() {
    UserAccount owner = users.save(
      TestAccounts.account(UUID.randomUUID(), UUID.randomUUID() + "@example.test", "fixture-hash", Instant.now()));
    UUID created = vault.create(owner, new VaultService.CreateVaultItemRequest("Präzise ✓", "https://example.test",
      "someone@example.test", null, true, null, 30, 7)).id();
    vault.update(owner, created, new VaultService.UpdateVaultItemRequest("Renamed ✓", "https://example.test/renamed",
      "someone@example.test", "Gx8!rT5#wQ2$kL7&mZ", null, 45, 3, null));
    UUID written = UUID.randomUUID();
    items.save(new VaultItem(written, owner.getId(), "Odd times", null, null, new byte[]{9, 8, 7}, "keynest.default.v1",
      null, Instant.parse("2026-12-31T23:59:59.123456789Z"), null, null,
      Instant.parse("2026-12-01T00:00:00.000000999Z"), Instant.parse("2026-12-01T00:00:00.000001Z")));

    var anchored = keyring.anchorLog().orElseThrow().load(owner.getId()).orElseThrow();
    assertThat(anchored.intents()).isEmpty();
    assertThat(anchored.item(created)).contains(committed(created));
    assertThat(anchored.item(written)).contains(committed(written));
  }

  private AnchorItemState committed(UUID id) {
    return jdbc.query("SELECT " + VaultAnchorRow.COLUMNS + " FROM vault_items WHERE id = ?",
      (row, number) -> VaultAnchorRow.read(row).state(), id).getFirst();
  }
}
