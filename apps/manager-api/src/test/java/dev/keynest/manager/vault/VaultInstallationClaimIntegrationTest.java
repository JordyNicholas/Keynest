package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.auth.UserAccountRepository;
import dev.keynest.manager.instance.ClaimLossAction;
import dev.keynest.manager.instance.InstallationClaim;
import dev.keynest.manager.instance.InstallationClaimLost;
import dev.keynest.manager.testing.TestAccounts;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * ADR-0027 §8 on the real write path: vault writes run in JPA transactions, and the fence check before their commit
 * reads on the transaction's own connection. Once another instance holds the fence, creates, updates and deletes are
 * refused and change nothing. The context records the loss instead of exiting.
 */
@SpringBootTest(properties = "keynest.rate-limit.enabled=false")
@Import(VaultInstallationClaimIntegrationTest.RecordLoss.class)
class VaultInstallationClaimIntegrationTest {

  @TestConfiguration
  static class RecordLoss {
    static final AtomicInteger LOSSES = new AtomicInteger();

    @Bean
    @Primary
    ClaimLossAction recordLoss() {
      return LOSSES::incrementAndGet;
    }
  }

  @Autowired
  VaultService vault;
  @Autowired
  VaultItemRepository items;
  @Autowired
  UserAccountRepository users;
  @Autowired
  InstallationClaim claim;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PlatformTransactionManager transactions;

  @Test
  void writesAreRefusedOnceTheFenceIsNoLongerThisInstances() {
    assertThat(claim.active()).isTrue();
    assertThat(transactions).isInstanceOf(JpaTransactionManager.class);
    UserAccount owner = users.save(
      TestAccounts.account(UUID.randomUUID(), UUID.randomUUID() + "@example.test", "fixture-hash", Instant.now()));
    UUID id = create(owner, "Mail").id();
    long fence = fence();

    // The fence moves inside the write's own transaction, uncommitted: only a check on that connection sees it.
    assertThatThrownBy(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
      jdbc.update("UPDATE installation_fence SET generation = generation + 100");
      items.findById(id).orElseThrow().setLabel("Renamed");
    })).isInstanceOf(InstallationClaimLost.class);
    assertThat(items.findById(id).orElseThrow().getLabel()).isEqualTo("Mail");
    assertThat(fence()).isEqualTo(fence);
    assertThat(RecordLoss.LOSSES).hasValue(1);

    long count = items.count();
    assertThatThrownBy(() -> create(owner, "Late")).isInstanceOf(InstallationClaimLost.class);
    assertThatThrownBy(() -> vault.update(owner, id,
      new VaultService.UpdateVaultItemRequest("Late", null, null, null, null, null, null)))
      .isInstanceOf(InstallationClaimLost.class);
    assertThatThrownBy(() -> vault.delete(owner, id)).isInstanceOf(InstallationClaimLost.class);
    assertThat(items.count()).isEqualTo(count);
    assertThat(items.findById(id).orElseThrow().getLabel()).isEqualTo("Mail");
    assertThat(claim.holdsForJob()).isFalse();
  }

  private long fence() {
    return jdbc.queryForObject("SELECT generation FROM installation_fence", Long.class);
  }

  private VaultService.VaultItemView create(UserAccount owner, String label) {
    return vault.create(owner, new VaultService.CreateVaultItemRequest(label, "https://example.test/" + label.length(),
      "someone@example.test", null, true, null, null, null));
  }
}
