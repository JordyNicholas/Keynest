package dev.keynest.manager.notification;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:expiry-outbox;MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
class ExpiryOutboxIntegrationTest {
  private static final Instant NOW = Instant.parse("2026-11-12T12:00:00Z");
  private static final OffsetDateTime OLD = OffsetDateTime.parse("2026-08-01T12:00:00Z");

  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  ExpiryOutbox outbox;
  @Autowired
  ExpiryReminderClaims claims;
  @Autowired
  ExpiryReminderTiming timing;
  @Autowired
  AccountExpiryWindows accounts;

  @Test
  void queuesDueItemsOnceAndRemovesRowsWhenTheirVaultItemIsDeleted() {
    UUID user = UUID.randomUUID();
    jdbc.update(
      "INSERT INTO users (id, email, password_hash, created_at, legacy_access_granted) VALUES (?, ?, ?, ?, TRUE)", user,
      user + "@example.test", "test-hash", OLD);

    UUID due = insertItem(user, OffsetDateTime.parse("2026-11-19T12:00:00Z"), null);
    UUID fallback = insertItem(user, null, null);
    insertItem(user, OffsetDateTime.parse("2026-11-20T12:00:00Z"), null);
    insertItem(user, null, OffsetDateTime.parse("2026-11-10T12:00:00Z"));

    outbox.enqueueDue(NOW);
    outbox.enqueueDue(NOW);

    assertThat(jdbc.query("SELECT vault_item_id FROM expiry_notification_outbox WHERE status = 'PENDING'",
      (rs, row) -> rs.getObject(1, UUID.class))).containsExactlyInAnyOrder(due, fallback);
    jdbc.update("DELETE FROM vault_items WHERE id = ?", due);
    assertThat(
      jdbc.query("SELECT vault_item_id FROM expiry_notification_outbox", (rs, row) -> rs.getObject(1, UUID.class)))
      .containsExactly(fallback);
    jdbc.update("DELETE FROM users WHERE id = ?", user);
  }

  /**
   * ADR-0033 §5, T26: an item under a site's rules, or its own page rules, with no expiry date of its own gets the
   * reminder the owner's account rules give (the default rules' 90 days from August 1 have passed). A credential kind's
   * item does not: its kind has its own rules.
   */
  @Test
  void itemsUnderSiteOrPageRulesTakeTheAccountWindow() {
    UUID user = UUID.randomUUID();
    jdbc.update(
      "INSERT INTO users (id, email, password_hash, created_at, legacy_access_granted) VALUES (?, ?, ?, ?, TRUE)", user,
      user + "@example.test", "test-hash", OLD);
    try {
      UUID site = insertItem(user, null, null, "keynest.site.example.com.2026-12-01");
      UUID page = insertItem(user, null, null, "keynest.page.0123456789abcdef0123456789abcdef");
      UUID kind = insertItem(user, null, null, "keynest.kind.api-token.v1");
      UUID siteRecent = insertItem(user, null, OffsetDateTime.parse("2026-11-01T12:00:00Z"),
        "keynest.site.example.org.2026-12-01");

      outbox.enqueueDue(NOW);

      assertThat(jdbc.query("SELECT vault_item_id FROM expiry_notification_outbox WHERE vault_item_id IN (?, ?, ?, ?)",
        (rs, row) -> rs.getObject(1, UUID.class), site, page, kind, siteRecent)).containsExactlyInAnyOrder(site, page);
    } finally {
      jdbc.update("DELETE FROM vault_items WHERE user_id = ?", user);
      jdbc.update("DELETE FROM users WHERE id = ?", user);
    }
  }

  /**
   * One owner's unreadable stored rules give that owner's items no window but do not stop the scan: another owner's
   * items, before and after it, are still queued. Earlier custom account rules take the current window too.
   */
  @Test
  void unreadableAccountRulesDoNotStopTheScan() {
    UUID broken = UUID.randomUUID();
    UUID healthy = UUID.randomUUID();
    for (UUID user : new UUID[]{broken, healthy})
      jdbc.update(
        "INSERT INTO users (id, email, password_hash, created_at, legacy_access_granted) VALUES (?, ?, ?, ?, TRUE)",
        user, user + "@example.test", "test-hash", OLD);
    jdbc.update("UPDATE users SET password_policy = ? WHERE id = ?", "{not json", broken);
    try {
      UUID unreadable = insertItem(broken, null, null, "keynest.site.example.com.2026-12-01");
      UUID custom = insertItem(healthy, null, null, "keynest.account.0123456789abcdef");
      UUID site = insertItem(healthy, null, null, "keynest.site.example.net.2026-12-01");

      outbox.enqueueDue(NOW);

      assertThat(jdbc.query("SELECT vault_item_id FROM expiry_notification_outbox WHERE vault_item_id IN (?, ?, ?)",
        (rs, row) -> rs.getObject(1, UUID.class), unreadable, custom, site)).containsExactlyInAnyOrder(custom, site);
    } finally {
      jdbc.update("DELETE FROM vault_items WHERE user_id IN (?, ?)", broken, healthy);
      jdbc.update("DELETE FROM users WHERE id IN (?, ?)", broken, healthy);
    }
  }

  @Test
  void retriesAfterBackoffAndRejectsExpiredOrReplacedClaimTokens() {
    var key = pendingReminder();
    try {
      UUID first = UUID.randomUUID();
      UUID second = UUID.randomUUID();
      UUID third = UUID.randomUUID();
      Instant leaseEnd = NOW.plusSeconds(30);
      Instant retryAt = NOW.plusSeconds(60);

      assertThat(claims.claim(key, first, NOW, leaseEnd, 3)).isTrue();
      assertThat(claims.claim(key, second, NOW, leaseEnd, 3)).isFalse();
      assertThat(claims.retry(key, first, NOW, retryAt)).isTrue();
      assertThat(claims.claim(key, second, leaseEnd, retryAt, 3)).isFalse();
      assertThat(claims.claim(key, second, retryAt, retryAt.plusSeconds(30), 3)).isTrue();
      Instant reclaimedAt = retryAt.plusSeconds(30);
      assertThat(claims.finish(key, second, reclaimedAt, ExpiryReminderClaims.Result.SENT)).isFalse();
      assertThat(claims.claim(key, third, reclaimedAt, reclaimedAt.plusSeconds(30), 3)).isTrue();
      assertThat(claims.finish(key, second, reclaimedAt, ExpiryReminderClaims.Result.SENT)).isFalse();
      assertThat(claims.finish(key, third, reclaimedAt, ExpiryReminderClaims.Result.SENT)).isTrue();
      assertThat(status(key)).isEqualTo("SENT");
    } finally {
      jdbc.update("DELETE FROM vault_items WHERE id = ?", key.itemId());
    }
  }

  @Test
  void failsAnExhaustedLeaseOnlyAfterItExpires() {
    var key = pendingReminder();
    try {
      UUID token = UUID.randomUUID();
      Instant leaseEnd = NOW.plusSeconds(30);
      assertThat(claims.claim(key, token, NOW, leaseEnd, 1)).isTrue();
      assertThat(claims.failExhausted(NOW, 1)).isZero();
      assertThat(claims.claim(key, UUID.randomUUID(), leaseEnd, leaseEnd.plusSeconds(30), 1)).isFalse();
      assertThat(claims.failExhausted(leaseEnd, 1)).isEqualTo(1);
      assertThat(claims.failExhausted(leaseEnd, 1)).isZero();
      assertThat(status(key)).isEqualTo("FAILED");
    } finally {
      jdbc.update("DELETE FROM vault_items WHERE id = ?", key.itemId());
    }
  }

  @Test
  void dispatchesToTheCurrentOwnerAndCancelsStaleExpiry() {
    var valid = pendingReminder();
    var stale = pendingReminder();
    try {
      jdbc.update("UPDATE vault_items SET expires_at = ? WHERE id = ?", OffsetDateTime.parse("2026-11-14T12:00:00Z"),
        stale.itemId());
      UUID owner = jdbc.queryForObject("SELECT user_id FROM vault_items WHERE id = ?", UUID.class, valid.itemId());
      var delivered = new ArrayList<UUID>();
      var dispatcher = new ExpiryReminderDispatcher(jdbc, claims, timing, accounts, Clock.fixed(NOW, ZoneOffset.UTC),
        id -> {
          delivered.add(id);
          return ExpiryReminderDispatcher.Outcome.SENT;
        });

      dispatcher.dispatchBatch();
      dispatcher.dispatchBatch();

      assertThat(delivered).containsExactly(owner);
      assertThat(status(valid)).isEqualTo("SENT");
      assertThat(status(stale)).isEqualTo("CANCELLED");
    } finally {
      jdbc.update("DELETE FROM vault_items WHERE id IN (?, ?)", valid.itemId(), stale.itemId());
    }
  }

  private ExpiryReminderClaims.Key pendingReminder() {
    UUID user = UUID.randomUUID();
    jdbc.update(
      "INSERT INTO users (id, email, password_hash, created_at, legacy_access_granted) VALUES (?, ?, ?, ?, TRUE)", user,
      user + "@example.test", "test-hash", OLD);
    OffsetDateTime expiry = OffsetDateTime.parse("2026-11-13T12:00:00Z");
    UUID item = insertItem(user, expiry, null);
    jdbc.update("""
      INSERT INTO expiry_notification_outbox (vault_item_id, expires_at, queued_at)
      VALUES (?, ?, ?)
      """, item, expiry, OLD);
    return new ExpiryReminderClaims.Key(item, expiry.toInstant());
  }

  private String status(ExpiryReminderClaims.Key key) {
    return jdbc.queryForObject("SELECT status FROM expiry_notification_outbox WHERE vault_item_id = ?", String.class,
      key.itemId());
  }

  private UUID insertItem(UUID user, OffsetDateTime expiry, OffsetDateTime lastRotated) {
    return insertItem(user, expiry, lastRotated, "keynest.default.v1");
  }

  private UUID insertItem(UUID user, OffsetDateTime expiry, OffsetDateTime lastRotated, String policyId) {
    UUID id = UUID.randomUUID();
    jdbc.update("""
      INSERT INTO vault_items (
        id, user_id, label, envelope_bytes, policy_id, expires_at, last_rotated_at,
        notify_before_days, created_at, updated_at
      ) VALUES (?, ?, 'Example', ?, ?, ?, ?, 7, ?, ?)
      """, id, user, new byte[]{1}, policyId, expiry, lastRotated, OLD, OLD);
    return id;
  }
}
