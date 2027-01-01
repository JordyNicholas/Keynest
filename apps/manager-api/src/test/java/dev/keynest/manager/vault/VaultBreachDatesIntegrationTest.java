package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThat;

import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.testing.TestAccounts;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * ADR-0045 §5: a password is only called changed when it was replaced in Keynest after the breach's last day ended
 * everywhere. Same settings as the health report's age test, so the dates can be written straight to the rows.
 */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.keyring.enabled=false",
  "keynest.vault.seal-format=v2", "keynest.vault.seal-floor=v2", "keynest.vault.aad-floor=v2",
  "spring.datasource.url=jdbc:h2:mem:item-aad-v2;MODE=PostgreSQL;DB_CLOSE_DELAY=-1"})
class VaultBreachDatesIntegrationTest {
  private static final LocalDate DAY = LocalDate.now(ZoneOffset.UTC).minusDays(30);
  private static final Instant ENDED = DAY.plusDays(1).atStartOfDay(ZoneOffset.UTC).plusHours(12).toInstant();
  private static final String SHARED = "Synth3tic-Shared-Key!4722";

  @Autowired
  TestAccounts accounts;
  @Autowired
  AuthService auth;
  @Autowired
  VaultService vault;
  @Autowired
  VaultBreachService breaches;
  @Autowired
  JdbcTemplate jdbc;
  private UserAccount owner;

  @BeforeEach
  void owner() {
    owner = auth.requireUser("Bearer " + accounts
      .register("breach-dates-" + UUID.randomUUID() + "@example.invalid", "Synthetic master passphrase!42").token());
  }

  @AfterEach
  void removeRows() {
    jdbc.update("delete from vault_items where user_id = ?", owner.getId());
  }

  private UUID create(String label, String password, Instant created, Instant changed) {
    UUID id = vault.create(owner, new VaultService.CreateVaultItemRequest(label, "https://" + label + ".example", null,
      password, password == null, null, null, 14)).id();
    jdbc.update("update vault_items set created_at = ?, last_rotated_at = ? where id = ?", Timestamp.from(created),
      changed == null ? null : Timestamp.from(changed), id);
    return id;
  }

  private List<VaultBreachService.Affected> check(String site, LocalDate lastDay) {
    return breaches.check(owner, new VaultBreachService.Search(List.of(site + ".example"), List.of(), lastDay))
      .affected();
  }

  @Test
  void comparesEachPasswordWithTheEndOfTheLastDay() {
    Instant before = ENDED.minus(400, ChronoUnit.DAYS);
    Instant after = ENDED.plus(5, ChronoUnit.DAYS);
    create("untouched", null, before, before);
    create("during", null, before, ENDED.minusSeconds(60));
    create("after", SHARED, before, ENDED.plusSeconds(60));
    create("added", null, after, after);
    create("restored", null, after, ENDED.plusSeconds(60));
    create("undated", null, before, null);
    create("shares", SHARED, after, after);

    assertThat(check("untouched", DAY)).singleElement().satisfies(item -> {
      assertThat(item.status()).isEqualTo(VaultBreachService.Status.CHANGE);
      assertThat(item.lastChangedAt()).isNull();
    });
    assertThat(check("during", DAY)).singleElement().satisfies(item -> {
      assertThat(item.status()).isEqualTo(VaultBreachService.Status.CHANGE);
      assertThat(item.lastChangedAt()).isNotNull();
    });
    assertThat(check("after", DAY)).singleElement().satisfies(item -> {
      assertThat(item.status()).isEqualTo(VaultBreachService.Status.CHANGED_SINCE);
      // The new password isn't the exposed one, so what shares it isn't listed.
      assertThat(item.sharedWith()).isEmpty();
    });
    // Added to Keynest after the breach, by hand or from a backup: that says nothing about how old the password is.
    for (String site : List.of("added", "restored"))
      assertThat(check(site, DAY)).singleElement()
        .satisfies(item -> assertThat(item.status()).isEqualTo(VaultBreachService.Status.ADDED_SINCE));
    assertThat(check("undated", DAY)).singleElement()
      .satisfies(item -> assertThat(item.status()).isEqualTo(VaultBreachService.Status.CHANGE));
    // Without a date every password counts as exposed, and what shares it is listed.
    assertThat(check("after", null)).singleElement().satisfies(item -> {
      assertThat(item.status()).isEqualTo(VaultBreachService.Status.NO_DATE);
      assertThat(item.sharedWith()).hasSize(1);
    });
  }
}
