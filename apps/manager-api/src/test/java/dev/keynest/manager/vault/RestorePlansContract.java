package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** ADR-0027 §4 evidence: restore plans shared by every API instance on one database. */
abstract class RestorePlansContract {
  private static final String SNAPSHOT_SENTINEL = "5e17".repeat(16);
  private static final String SESSION_SENTINEL = "synthetic-session-sentinel";
  private static final String CREDENTIAL_SENTINEL = "synthetic-credential-sentinel";

  private RestorePlansFixture first;
  private RestorePlansFixture second;

  /** A fresh, migrated database for each test. */
  abstract RestorePlansFixture database();

  @BeforeEach
  void instances() {
    first = database();
    first.jdbc().update("DELETE FROM restore_plans");
    second = first.another();
  }

  @AfterEach
  void close() {
    second.close();
    first.close();
  }

  private static VaultRestorePlans.Binding binding() {
    return new VaultRestorePlans.Binding(UUID.randomUUID(), SESSION_SENTINEL + UUID.randomUUID(), CREDENTIAL_SENTINEL);
  }

  private static VaultRestoreService.Preview preview() {
    return new VaultRestoreService.Preview(2, SNAPSHOT_SENTINEL, Instant.now(), true);
  }

  @Test
  void aPlanMadeOnOneInstanceAppliesOnceOnAnother() {
    var owner = binding();
    var ticket = first.plans().issue(owner, preview());
    assertThat(ticket.planId()).matches("[A-Za-z0-9_-]{43}");
    var plan = second.plans().consume(ticket.planId(), owner);
    assertThat(plan.itemCount()).isEqualTo(2);
    assertThat(plan.snapshot()).isEqualTo(SNAPSHOT_SENTINEL);
    assertThat(plan.binding()).isEqualTo(owner);
    assertThat(plan.expiresAt()).isEqualTo(ticket.expiresAt());
    assertThatThrownBy(() -> first.plans().consume(ticket.planId(), owner)).isInstanceOf(VaultRestoreFailure.class)
      .extracting(RestorePlansContract::code).isEqualTo(VaultRestoreFailure.Code.RESTORE_PLAN_INVALID);
    assertThatThrownBy(() -> second.plans().consume(ticket.planId(), owner)).isInstanceOf(VaultRestoreFailure.class)
      .extracting(RestorePlansContract::code).isEqualTo(VaultRestoreFailure.Code.RESTORE_PLAN_INVALID);
  }

  @Test
  void reviewedDecisionsSurviveTheRoundTrip() {
    var owner = binding();
    var target = UUID.randomUUID();
    var decisions = List.of(new VaultRestoreDecision(0, VaultRestoreDecision.Action.ADD, null),
      new VaultRestoreDecision(1, VaultRestoreDecision.Action.IGNORE, null),
      new VaultRestoreDecision(2, VaultRestoreDecision.Action.UPDATE, target));
    var preview = new VaultRestoreService.Preview(3, 1, 1, 1, List.of(), decisions, SNAPSHOT_SENTINEL, Instant.now(),
      true);
    var ticket = first.plans().issue(owner, preview);
    assertThat(ticket.newItemCount()).isEqualTo(1);
    assertThat(ticket.updatedItemCount()).isEqualTo(1);
    assertThat(ticket.skippedCount()).isEqualTo(1);
    var plan = second.plans().consume(ticket.planId(), owner);
    assertThat(plan.itemCount()).isEqualTo(3);
    assertThat(plan.decisions()).containsExactlyElementsOf(decisions);
  }

  @Test
  void anotherBindingLeavesThePlanInPlace() {
    var owner = binding();
    var ticket = first.plans().issue(owner, preview());
    var sameOwnerOtherSession = new VaultRestorePlans.Binding(owner.owner(), "other-session", owner.credential());
    var sameOwnerOtherCredential = new VaultRestorePlans.Binding(owner.owner(), owner.session(), "other-credential");
    for (var other : List.of(binding(), sameOwnerOtherSession, sameOwnerOtherCredential))
      assertThatThrownBy(() -> second.plans().consume(ticket.planId(), other)).isInstanceOf(VaultRestoreFailure.class)
        .extracting(RestorePlansContract::code).isEqualTo(VaultRestoreFailure.Code.RESTORE_PLAN_INVALID);
    assertThat(second.plans().consume(ticket.planId(), owner).itemCount()).isEqualTo(2);
  }

  @Test
  void malformedAndUnknownTicketsAreRefused() {
    var owner = binding();
    first.plans().issue(owner, preview());
    for (String token : java.util.Arrays.asList(null, "", "short", "A".repeat(42) + "!", "A".repeat(44),
      "A".repeat(43)))
      assertThatThrownBy(() -> second.plans().consume(token, owner)).isInstanceOf(VaultRestoreFailure.class)
        .extracting(RestorePlansContract::code).isEqualTo(VaultRestoreFailure.Code.RESTORE_PLAN_INVALID);
  }

  @Test
  void plansExpireAfterFiveMinutesOfDatabaseTime() {
    var owner = binding();
    var databaseNow = first.jdbc().queryForObject("SELECT CURRENT_TIMESTAMP", java.time.OffsetDateTime.class)
      .toInstant();
    var ticket = first.plans().issue(owner, preview());
    assertThat(ticket.expiresAt()).isBetween(databaseNow.plusSeconds(VaultRestorePlans.LIFETIME_SECONDS - 1),
      databaseNow.plusSeconds(VaultRestorePlans.LIFETIME_SECONDS + 5));
    var stored = first.jdbc().queryForObject("SELECT expires_at FROM restore_plans", java.time.OffsetDateTime.class);
    assertThat(stored.toInstant()).isEqualTo(ticket.expiresAt());
    // Ten seconds before its end the plan is not expired: cleanup keeps it.
    first.advance(VaultRestorePlans.LIFETIME_SECONDS - 10);
    assertThat(second.plans().removeExpired()).isZero();
    assertThat(rows()).isEqualTo(1);
    first.advance(10);
    assertThatThrownBy(() -> second.plans().consume(ticket.planId(), owner)).isInstanceOf(VaultRestoreFailure.class)
      .extracting(RestorePlansContract::code).isEqualTo(VaultRestoreFailure.Code.RESTORE_PLAN_INVALID);
    assertThat(second.plans().removeExpired()).isEqualTo(1);
    assertThat(rows()).isZero();
  }

  @Test
  void cleanupRemovesOnlyExpiredPlans() {
    var owner = binding();
    var stale = first.plans().issue(owner, preview());
    var live = first.plans().issue(owner, preview());
    // Only the first plan's five minutes pass; issuing would also remove it, so the scheduled cleanup must.
    first.jdbc().update(
      "UPDATE restore_plans SET expires_at = expires_at - INTERVAL '301' SECOND WHERE ticket_hash = ?",
      sha256(stale.planId()));
    assertThat(second.plans().removeExpired()).isEqualTo(1);
    assertThat(rows()).isEqualTo(1);
    assertThat(second.plans().removeExpired()).isZero();
    assertThat(second.plans().consume(live.planId(), owner).itemCount()).isEqualTo(2);
  }

  @Test
  void atMostSixtyFourPlansAreOpenPerInstallation() {
    var owner = binding();
    for (int i = 0; i < VaultRestorePlans.MAX_PLANS; i++)
      (i % 2 == 0 ? first : second).plans().issue(owner, preview());
    assertThatThrownBy(() -> first.plans().issue(owner, preview())).isInstanceOf(VaultRestoreFailure.class)
      .extracting(RestorePlansContract::code).isEqualTo(VaultRestoreFailure.Code.RESTORE_BUSY);
    assertThatThrownBy(() -> second.plans().issue(binding(), preview())).isInstanceOf(VaultRestoreFailure.class)
      .extracting(RestorePlansContract::code).isEqualTo(VaultRestoreFailure.Code.RESTORE_BUSY);
    assertThat(rows()).isEqualTo(VaultRestorePlans.MAX_PLANS);
    first.advance(VaultRestorePlans.LIFETIME_SECONDS);
    assertThatCode(() -> second.plans().issue(owner, preview())).doesNotThrowAnyException();
    assertThat(rows()).isEqualTo(1);
  }

  @Test
  void concurrentIssuersOnTwoInstancesNeverPassTheLimit() throws Exception {
    var owner = binding();
    int attempts = VaultRestorePlans.MAX_PLANS + 16;
    var start = new CountDownLatch(1);
    List<Callable<Boolean>> work = new ArrayList<>();
    for (int i = 0; i < attempts; i++) {
      var instance = i % 2 == 0 ? first : second;
      work.add(() -> {
        start.await();
        try {
          instance.plans().issue(owner, preview());
          return true;
        } catch (VaultRestoreFailure busy) {
          if (busy.code() != VaultRestoreFailure.Code.RESTORE_BUSY)
            throw busy;
          return false;
        }
      });
    }
    long issued;
    try (var executor = Executors.newFixedThreadPool(8)) {
      List<Future<Boolean>> results = new ArrayList<>();
      for (var task : work)
        results.add(executor.submit(task));
      start.countDown();
      issued = 0;
      for (var result : results)
        if (result.get())
          issued++;
    }
    assertThat(issued).isEqualTo(VaultRestorePlans.MAX_PLANS);
    assertThat(rows()).isEqualTo(VaultRestorePlans.MAX_PLANS);
  }

  @Test
  void onlyOneConcurrentConsumerAcrossInstancesWins() throws Exception {
    var owner = binding();
    for (int round = 0; round < 5; round++) {
      var ticket = first.plans().issue(owner, preview());
      var start = new CountDownLatch(1);
      List<Callable<Boolean>> work = new ArrayList<>();
      for (int i = 0; i < 6; i++) {
        var instance = i % 2 == 0 ? first : second;
        work.add(() -> {
          start.await();
          try {
            instance.plans().consume(ticket.planId(), owner);
            return true;
          } catch (VaultRestoreFailure denied) {
            if (denied.code() != VaultRestoreFailure.Code.RESTORE_PLAN_INVALID)
              throw denied;
            return false;
          }
        });
      }
      long winners = 0;
      try (var executor = Executors.newFixedThreadPool(6)) {
        List<Future<Boolean>> results = new ArrayList<>();
        for (var task : work)
          results.add(executor.submit(task));
        start.countDown();
        for (var result : results)
          if (result.get())
            winners++;
      }
      assertThat(winners).isEqualTo(1);
    }
    assertThat(rows()).isZero();
  }

  @Test
  void plansSurviveARestart() {
    var owner = binding();
    var ticket = first.plans().issue(owner, preview());
    // Every instance stops; the database keeps the plan.
    var restarted = second.another();
    second.close();
    first.close();
    first = restarted;
    second = restarted.another();
    assertThat(second.plans().consume(ticket.planId(), owner).itemCount()).isEqualTo(2);
  }

  @Test
  void rowsHoldNoSentinelsAndOpenOnlyWithTheirTicket() {
    var owner = binding();
    var ticket = first.plans().issue(owner, preview());
    var row = first.jdbc().queryForMap("SELECT * FROM restore_plans");
    StringBuilder stored = new StringBuilder();
    for (var value : row.values()) {
      if (value instanceof byte[] bytes) {
        stored.append(new String(bytes, StandardCharsets.ISO_8859_1)).append(' ');
        stored.append(HexFormat.of().formatHex(bytes)).append(' ');
      } else
        stored.append(value).append(' ');
    }
    assertThat(stored.toString()).doesNotContain(SNAPSHOT_SENTINEL, SESSION_SENTINEL, CREDENTIAL_SENTINEL,
      ticket.planId());
    // Another ticket placed on this row (its hash written over the ID) does not open the plan.
    var other = first.plans().issue(binding(), preview());
    first.jdbc().update("DELETE FROM restore_plans WHERE owner_id <> ?", owner.owner());
    first.jdbc().update("UPDATE restore_plans SET ticket_hash = ?", sha256(other.planId()));
    assertThatThrownBy(() -> second.plans().consume(other.planId(), owner)).isInstanceOf(VaultRestoreFailure.class)
      .extracting(RestorePlansContract::code).isEqualTo(VaultRestoreFailure.Code.RESTORE_PLAN_INVALID);
  }

  @Test
  void changedExpiryOwnerOrBindingColumnsAreRefused() {
    var owner = binding();
    var later = first.plans().issue(owner, preview());
    first.jdbc().update("UPDATE restore_plans SET expires_at = expires_at + INTERVAL '1' MINUTE");
    assertThatThrownBy(() -> second.plans().consume(later.planId(), owner)).isInstanceOf(VaultRestoreFailure.class)
      .extracting(RestorePlansContract::code).isEqualTo(VaultRestoreFailure.Code.RESTORE_PLAN_INVALID);

    var victim = binding();
    var attacker = binding();
    var moved = first.plans().issue(victim, preview());
    first.jdbc().update("UPDATE restore_plans SET owner_id = ?, binding_digest = ? WHERE ticket_hash = ?",
      attacker.owner(), VaultRestorePlans.bindingDigest(attacker), sha256(moved.planId()));
    assertThatThrownBy(() -> second.plans().consume(moved.planId(), attacker)).isInstanceOf(VaultRestoreFailure.class)
      .extracting(RestorePlansContract::code).isEqualTo(VaultRestoreFailure.Code.RESTORE_PLAN_INVALID);

    var sealedSwap = first.plans().issue(owner, preview());
    first.jdbc().update("UPDATE restore_plans SET sealed = ? WHERE ticket_hash = ?", new byte[]{1, 2, 3},
      sha256(sealedSwap.planId()));
    assertThatThrownBy(() -> second.plans().consume(sealedSwap.planId(), owner)).isInstanceOf(VaultRestoreFailure.class)
      .extracting(RestorePlansContract::code).isEqualTo(VaultRestoreFailure.Code.RESTORE_PLAN_INVALID);
  }

  @Test
  void anUnavailableDatabaseIsAFixedFailure() {
    var owner = binding();
    var ticket = first.plans().issue(owner, preview());
    second.close();
    for (Runnable call : List.<Runnable>of(() -> second.plans().issue(owner, preview()),
      () -> second.plans().consume(ticket.planId(), owner), () -> second.plans().removeExpired()))
      assertThatThrownBy(call::run).isInstanceOf(VaultRestoreFailure.class).extracting(RestorePlansContract::code)
        .isEqualTo(VaultRestoreFailure.Code.RESTORE_FAILED);
    second = first.another();
    assertThat(second.plans().consume(ticket.planId(), owner).itemCount()).isEqualTo(2);
  }

  @Test
  void ticketsAndPlansNeverPrintTheirContents() {
    var owner = binding();
    var ticket = first.plans().issue(owner, preview());
    assertThat(ticket.toString()).doesNotContain(ticket.planId());
    var plan = second.plans().consume(ticket.planId(), owner);
    assertThat(plan.toString()).doesNotContain(SNAPSHOT_SENTINEL, SESSION_SENTINEL);
  }

  private static VaultRestoreFailure.Code code(Throwable failure) {
    return ((VaultRestoreFailure) failure).code();
  }

  private long rows() {
    Long count = first.jdbc().queryForObject("SELECT COUNT(*) FROM restore_plans", Long.class);
    return count == null ? 0 : count;
  }

  private static byte[] sha256(String token) {
    try {
      return java.security.MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
    } catch (java.security.NoSuchAlgorithmException failure) {
      throw new IllegalStateException(failure);
    }
  }
}
