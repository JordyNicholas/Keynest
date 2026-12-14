package dev.keynest.manager.vault;

import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.testing.TestAccounts;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The batch delete guard runs inside the deleting transaction, before and after the delete; a refusal rolls back. */
@SpringBootTest(properties = "keynest.rate-limit.enabled=false")
class VaultBatchDeleteAuthorizationIntegrationTest {
  @Autowired
  TestAccounts accounts;
  @Autowired
  AuthService auth;
  @Autowired
  VaultService vault;
  @Autowired
  VaultItemRepository items;
  @Autowired
  VaultBatchDeleteService batch;

  @Test
  void aGuardThatFailsAfterTheDeleteRollsEveryItemBack() {
    var owner = owner();
    var ids = List.of(create(owner), create(owner));
    var calls = new AtomicInteger();
    assertThatThrownBy(() -> batch.delete(owner.getId(), ids, () -> {
      if (calls.incrementAndGet() == 2)
        throw new VaultBatchDeleteFailure(VaultBatchDeleteFailure.Code.DELETE_SESSION_REQUIRED);
    })).isInstanceOfSatisfying(VaultBatchDeleteFailure.class,
      failure -> assertThat(failure.code()).isEqualTo(VaultBatchDeleteFailure.Code.DELETE_SESSION_REQUIRED));
    assertThat(calls).hasValue(2);
    assertThat(items.findByUserIdAndIdIn(owner.getId(), ids)).hasSize(2);
  }

  @Test
  void aGuardThatFailsFirstTouchesNothingAndUnexpectedErrorsStayFixed() {
    var owner = owner();
    var ids = List.of(create(owner));
    assertThatThrownBy(() -> batch.delete(owner.getId(), ids, () -> {
      throw new VaultBatchDeleteFailure(VaultBatchDeleteFailure.Code.DELETE_REAUTH_FAILED);
    })).isInstanceOfSatisfying(VaultBatchDeleteFailure.class,
      failure -> assertThat(failure.code()).isEqualTo(VaultBatchDeleteFailure.Code.DELETE_REAUTH_FAILED));
    assertThatThrownBy(() -> batch.delete(owner.getId(), ids, () -> {
      throw new IllegalStateException("synthetic store detail");
    })).isInstanceOfSatisfying(VaultBatchDeleteFailure.class, failure -> {
      assertThat(failure.code()).isEqualTo(VaultBatchDeleteFailure.Code.DELETE_FAILED);
      assertThat(failure.getMessage()).doesNotContain("synthetic store detail");
    });
    assertThat(items.findByUserIdAndIdIn(owner.getId(), ids)).hasSize(1);
  }

  @Test
  void theServiceRefusesDuplicatesEmptyAndOverCapLists() {
    var owner = owner();
    UUID id = create(owner);
    Runnable allow = () -> {
    };
    assertThatThrownBy(() -> batch.delete(owner.getId(), List.of(id, id), allow)).isInstanceOfSatisfying(
      VaultBatchDeleteFailure.class,
      failure -> assertThat(failure.code()).isEqualTo(VaultBatchDeleteFailure.Code.DELETE_INVALID_REQUEST));
    assertThatThrownBy(() -> batch.delete(owner.getId(), List.of(), allow)).isInstanceOfSatisfying(
      VaultBatchDeleteFailure.class,
      failure -> assertThat(failure.code()).isEqualTo(VaultBatchDeleteFailure.Code.DELETE_INVALID_REQUEST));
    var tooMany = java.util.stream.Stream.generate(UUID::randomUUID).limit(VaultBatchDeleteService.MAX_ITEMS + 1)
      .toList();
    assertThatThrownBy(() -> batch.delete(owner.getId(), tooMany, allow)).isInstanceOfSatisfying(
      VaultBatchDeleteFailure.class,
      failure -> assertThat(failure.code()).isEqualTo(VaultBatchDeleteFailure.Code.DELETE_LIMIT_EXCEEDED));
    assertThat(items.findByUserIdAndIdIn(owner.getId(), List.of(id))).hasSize(1);
  }

  private dev.keynest.manager.auth.UserAccount owner() {
    return auth.requireUser("Bearer " + accounts
      .register("batch-auth-" + UUID.randomUUID() + "@example.invalid", "Synthetic batch passphrase!42").token());
  }

  private UUID create(dev.keynest.manager.auth.UserAccount owner) {
    return vault
      .create(owner, new VaultService.CreateVaultItemRequest("Synthetic", null, null, null, true, null, null, null))
      .id();
  }
}
