package dev.keynest.manager.security;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import dev.keynest.manager.security.SecurityEventLogger.Action;
import dev.keynest.manager.security.SecurityEventLogger.Outcome;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/** ADR-0027 §7: what reaches {@code security_events}, on H2 and on PostgreSQL. */
abstract class SecurityEventStoreContract {
  private HikariDataSource source;
  private JdbcTemplate jdbc;

  /** A JDBC URL, user and password of a database these tests may migrate and share. */
  abstract String[] database();

  @BeforeEach
  void open() {
    String[] db = database();
    Flyway.configure().dataSource(new DriverManagerDataSource(db[0], db[1], db[2])).locations("classpath:db/migration")
      .load().migrate();
    HikariConfig config = new HikariConfig();
    config.setJdbcUrl(db[0]);
    config.setUsername(db[1]);
    config.setPassword(db[2]);
    config.setMaximumPoolSize(4);
    source = new HikariDataSource(config);
    jdbc = new JdbcTemplate(source);
    jdbc.update("DELETE FROM security_events");
  }

  @AfterEach
  void close() {
    source.close();
  }

  private SecurityEventStore store(int capacity) {
    return new SecurityEventStore(source, capacity, System::nanoTime, false);
  }

  private UUID account(String name) {
    UUID id = UUID.randomUUID();
    jdbc.update("INSERT INTO users (id, email, password_hash, created_at, legacy_access_granted) "
      + "VALUES (?, ?, ?, CURRENT_TIMESTAMP, TRUE)", id, name + "-" + id + "@example.test", "x");
    return id;
  }

  @Test
  void rowsKeepTheLogLinesFixedFieldsAndOnlyTheirExtraFields() {
    var store = store(100);
    UUID owner = account("owner");
    UUID request = UUID.randomUUID();
    UUID mismatch = UUID.randomUUID();
    UUID compaction = UUID.randomUUID();
    UUID item = UUID.randomUUID();
    UUID suggestion = UUID.randomUUID();
    Instant at = Instant.now().truncatedTo(ChronoUnit.MILLIS);
    store.offer(SecurityEvent.request(request, at, Action.VAULT_LIST, Outcome.SUCCESS, 200, owner));
    store
      .offer(SecurityEvent.job(mismatch, at, Action.VAULT_ANCHOR_MISMATCH, Outcome.REJECTED, item, "older", Map.of()));
    store.offer(SecurityEvent.job(compaction, at, Action.VAULT_ANCHOR_COMPACTION, Outcome.SUCCESS, null, null,
      Map.of("failed", 0L, "compacted", 3L, "busy", 1L, "below_threshold", 2L)));
    store
      .offer(SecurityEvent.request(suggestion, at, Action.AI_RULES_SUGGEST, Outcome.SUCCESS, 200, owner, "UNREADABLE"));
    assertThat(store.flush()).isEqualTo(4);

    var row = jdbc.queryForMap("SELECT * FROM security_events WHERE event_id = ?", request);
    assertThat(((Number) row.get("schema_version")).intValue()).isOne();
    assertThat(
      jdbc.queryForObject("SELECT occurred_at FROM security_events WHERE event_id = ?", Timestamp.class, request)
        .toInstant())
      .isEqualTo(at);
    assertThat(row.get("action")).isEqualTo("VAULT_LIST");
    assertThat(row.get("outcome")).isEqualTo("SUCCESS");
    assertThat(((Number) row.get("http_status")).intValue()).isEqualTo(200);
    assertThat(row.get("account_id")).isEqualTo(owner);
    assertThat(row.get("item_id")).isNull();
    assertThat(row.get("mismatch")).isNull();
    assertThat(row.get("counts")).isNull();
    assertThat(row.get("result")).isNull();
    // ADR-0039 follow-up: an AI request's fixed result, never text from the owner or the provider.
    assertThat(jdbc.queryForObject("SELECT result FROM security_events WHERE event_id = ?", String.class, suggestion))
      .isEqualTo("UNREADABLE");

    row = jdbc.queryForMap("SELECT * FROM security_events WHERE event_id = ?", mismatch);
    assertThat(((Number) row.get("http_status")).intValue()).isZero();
    assertThat(row.get("account_id")).isNull();
    assertThat(row.get("item_id")).isEqualTo(item);
    assertThat(row.get("mismatch")).isEqualTo("older");

    assertThat(jdbc.queryForObject("SELECT counts FROM security_events WHERE event_id = ?", String.class, compaction))
      .isEqualTo("compacted=3 below_threshold=2 busy=1 failed=0");
    assertThat(store.dropped()).isZero();
  }

  @Test
  void deletingAnAccountKeepsItsEventsWithoutTheAccount() {
    var store = store(100);
    UUID kept = account("kept");
    UUID later = account("later");
    UUID before = account("before");
    UUID keptEvent = UUID.randomUUID();
    UUID laterEvent = UUID.randomUUID();
    UUID beforeEvent = UUID.randomUUID();
    store.offer(SecurityEvent.request(keptEvent, Instant.now(), Action.VAULT_READ, Outcome.SUCCESS, 200, kept));
    store.offer(SecurityEvent.request(laterEvent, Instant.now(), Action.VAULT_READ, Outcome.SUCCESS, 200, later));
    store.offer(SecurityEvent.request(beforeEvent, Instant.now(), Action.VAULT_READ, Outcome.SUCCESS, 200, before));
    // Deleted while its event waits in the queue: the event is still written, without the account.
    jdbc.update("DELETE FROM users WHERE id = ?", before);
    assertThat(store.flush()).isEqualTo(3);
    assertThat(account(beforeEvent)).isNull();
    // Deleted later: the next retention run removes the account ID and keeps the event.
    jdbc.update("DELETE FROM users WHERE id = ?", later);
    assertThat(store.deleteOlderThan(Duration.ofDays(90), 10, 100)).isZero();

    assertThat(account(keptEvent)).isEqualTo(kept);
    assertThat(account(laterEvent)).isNull();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM security_events", Long.class)).isEqualTo(3L);
  }

  @Test
  void writingEventsTakesNoLockOnTheOwnersAccountRow() throws Exception {
    var store = store(100);
    UUID owner = account("locked");
    store.offer(SecurityEvent.request(UUID.randomUUID(), Instant.now(), Action.AUTH_ME, Outcome.SUCCESS, 200, owner));
    // A password change or restore holds the owner's row for update; the writer must not wait for it.
    try (var connection = source.getConnection()) {
      connection.setAutoCommit(false);
      try (var lock = connection.prepareStatement("SELECT id FROM users WHERE id = ? FOR UPDATE")) {
        lock.setObject(1, owner);
        lock.executeQuery().close();
      }
      long started = System.nanoTime();
      assertThat(store.flush()).isOne();
      assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
      connection.rollback();
    }
  }

  private UUID account(UUID event) {
    return jdbc.queryForObject("SELECT account_id FROM security_events WHERE event_id = ?", UUID.class, event);
  }

  @Test
  void aFullQueueDropsAndCountsWithoutThrowing() {
    var store = store(2);
    for (int i = 0; i < 5; i++)
      assertThatCode(() -> store
        .offer(SecurityEvent.request(UUID.randomUUID(), Instant.now(), Action.AUTH_ME, Outcome.SUCCESS, 200, null)))
        .doesNotThrowAnyException();
    assertThat(store.dropped()).isEqualTo(3);
    assertThat(store.flush()).isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM security_events", Long.class)).isEqualTo(2L);
  }

  @Test
  void anUnavailableDatabaseDropsTheQueueAfterOneFailedBatchAndCountsIt() {
    int events = SecurityEventStore.BATCH * 2 + 7;
    var store = store(events);
    for (int i = 0; i < events; i++)
      store.offer(SecurityEvent.request(UUID.randomUUID(), Instant.now(), Action.AUTH_ME, Outcome.SUCCESS, 200, null));
    source.close();
    assertThatCode(() -> assertThat(store.flush()).isZero()).doesNotThrowAnyException();
    assertThat(store.dropped()).isEqualTo(events);
  }

  @Test
  void aFailingBatchWritesNothingOfItAndTheNextBatchStillLands() {
    var store = store(100);
    UUID duplicate = UUID.randomUUID();
    store.offer(SecurityEvent.request(duplicate, Instant.now(), Action.AUTH_ME, Outcome.SUCCESS, 200, null));
    assertThat(store.flush()).isOne();
    store.offer(SecurityEvent.request(UUID.randomUUID(), Instant.now(), Action.AUTH_ME, Outcome.SUCCESS, 200, null));
    store.offer(SecurityEvent.request(duplicate, Instant.now(), Action.AUTH_ME, Outcome.SUCCESS, 200, null));
    assertThat(store.flush()).isZero();
    assertThat(store.dropped()).isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM security_events", Long.class)).isOne();
    store.offer(SecurityEvent.request(UUID.randomUUID(), Instant.now(), Action.AUTH_ME, Outcome.SUCCESS, 200, null));
    assertThat(store.flush()).isOne();
  }

  @Test
  void retentionDeletesOnlyOlderRowsByDatabaseTime() {
    var store = store(100);
    UUID old = UUID.randomUUID();
    UUID recent = UUID.randomUUID();
    store.offer(SecurityEvent.request(old, Instant.now(), Action.AUTH_ME, Outcome.SUCCESS, 200, null));
    store.offer(SecurityEvent.request(recent, Instant.now(), Action.AUTH_ME, Outcome.SUCCESS, 200, null));
    store.flush();
    jdbc.update("UPDATE security_events SET occurred_at = CURRENT_TIMESTAMP - INTERVAL '91' DAY WHERE event_id = ?",
      old);
    jdbc.update("UPDATE security_events SET occurred_at = CURRENT_TIMESTAMP - INTERVAL '89' DAY WHERE event_id = ?",
      recent);

    assertThat(store.deleteOlderThan(Duration.ofDays(90), 10, 100)).isOne();
    assertThat(jdbc.queryForList("SELECT event_id FROM security_events", UUID.class)).containsExactly(recent);
    assertThat(store.deleteOlderThan(Duration.ofDays(90), 10, 100)).isZero();
  }

  @Test
  void retentionDeletesInBatchesUntilNoneAreLeftOrItsLimit() {
    var store = store(100);
    for (int i = 0; i < 5; i++)
      store.offer(SecurityEvent.request(UUID.randomUUID(), Instant.now(), Action.AUTH_ME, Outcome.SUCCESS, 200, null));
    store.flush();
    jdbc.update("UPDATE security_events SET occurred_at = CURRENT_TIMESTAMP - INTERVAL '2' DAY");
    assertThat(store.deleteOlderThan(Duration.ofDays(1), 2, 2)).as("stops at two batches").isEqualTo(4);
    assertThat(store.deleteOlderThan(Duration.ofDays(1), 2, 2)).as("stops below the batch size").isOne();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM security_events", Long.class)).isZero();
  }

  @Test
  void theBackgroundWriterWritesWithoutBeingAskedAndAStopWritesTheRest() throws Exception {
    var store = new SecurityEventStore(source, 100, System::nanoTime, true);
    UUID first = UUID.randomUUID();
    store.offer(SecurityEvent.request(first, Instant.now(), Action.AUTH_ME, Outcome.SUCCESS, 200, null));
    long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
    while (jdbc.queryForObject("SELECT COUNT(*) FROM security_events", Long.class) == 0 && System.nanoTime() < deadline)
      Thread.sleep(50);
    assertThat(jdbc.queryForList("SELECT event_id FROM security_events", UUID.class)).containsExactly(first);
    UUID last = UUID.randomUUID();
    store.offer(SecurityEvent.request(last, Instant.now(), Action.AUTH_LOGOUT, Outcome.SUCCESS, 200, null));
    store.close();
    assertThat(jdbc.queryForList("SELECT event_id FROM security_events", UUID.class)).contains(first, last);
    assertThat(store.dropped()).isZero();
  }

  @Test
  void closingWritesWhatIsQueuedAndRefusesLaterEvents() {
    var store = store(100);
    UUID queued = UUID.randomUUID();
    store.offer(SecurityEvent.request(queued, Instant.now(), Action.AUTH_LOGOUT, Outcome.SUCCESS, 200, null));
    store.close();
    assertThat(jdbc.queryForList("SELECT event_id FROM security_events", UUID.class)).containsExactly(queued);
    store.offer(SecurityEvent.request(UUID.randomUUID(), Instant.now(), Action.AUTH_ME, Outcome.SUCCESS, 200, null));
    assertThat(store.dropped()).isOne();
  }

  @Test
  void dropsAreWarnedAtMostOncePerInterval() {
    AtomicLong now = new AtomicLong();
    var store = new SecurityEventStore(source, 1, now::get, false);
    var warnings = LogCapture.of(SecurityEventStore.class);
    try {
      for (int i = 0; i < 4; i++)
        store
          .offer(SecurityEvent.request(UUID.randomUUID(), Instant.now(), Action.AUTH_ME, Outcome.SUCCESS, 200, null));
      assertThat(warnings.messages()).hasSize(1);
      now.addAndGet(SecurityEventStore.WARNING_INTERVAL.toNanos());
      store.offer(SecurityEvent.request(UUID.randomUUID(), Instant.now(), Action.AUTH_ME, Outcome.SUCCESS, 200, null));
      List<String> messages = warnings.messages();
      assertThat(messages).hasSize(2);
      assertThat(messages.get(1)).contains("3 dropped since the last warning");
      assertThat(store.dropped()).isEqualTo(4);
    } finally {
      warnings.close();
    }
  }
}
