package dev.keynest.manager.limits;

import static org.assertj.core.api.Assertions.assertThat;

import com.zaxxer.hikari.HikariConfig;
import dev.keynest.manager.config.RateLimitProperties;
import dev.keynest.manager.keyring.LimitsKey;
import dev.keynest.manager.keyring.LimitsKeys;
import dev.keynest.manager.limits.RateLimitWindows.Outcome;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** ADR-0027 §2: rate limit windows shared through the database, on H2 and on PostgreSQL. */
abstract class RateLimitWindowsContract {
  static final String ROUTE = "/api/v1/auth/login";
  static final String CLIENT = "198.51.100.7";

  private final List<LimiterPool> pools = new ArrayList<>();
  private final LimitsKey key = LimitsKeys.random();
  JdbcTemplate jdbc;
  private RateLimitProperties properties;

  /** The connection settings of a migrated database; rows left by an earlier test are removed before each test. */
  abstract HikariConfig database();

  @BeforeEach
  void clean() {
    HikariConfig database = database();
    jdbc = new JdbcTemplate(
      new DriverManagerDataSource(database.getJdbcUrl(), database.getUsername(), database.getPassword()));
    jdbc.update("DELETE FROM rate_limit_windows");
    properties = new RateLimitProperties();
    properties.setLimit(5);
    properties.setWindowSeconds(60);
    properties.setMaxEntries(100);
  }

  @AfterEach
  void close() {
    pools.forEach(LimiterPool::close);
    key.close();
  }

  @Test
  void admitsTheLimitThenRefusesUntilTheWindowEnds() {
    RateLimitWindows windows = instance();
    for (int i = 0; i < 5; i++)
      assertThat(windows.hit(ROUTE, CLIENT)).isEqualTo(Outcome.ALLOWED);
    assertThat(windows.hit(ROUTE, CLIENT)).isEqualTo(Outcome.LIMITED);
    assertThat(windows.hit(ROUTE, CLIENT)).isEqualTo(Outcome.LIMITED);
    // Other routes and other clients have windows of their own.
    assertThat(windows.hit("/api/v1/tools/validate", CLIENT)).isEqualTo(Outcome.ALLOWED);
    assertThat(windows.hit(ROUTE, "198.51.100.8")).isEqualTo(Outcome.ALLOWED);

    jdbc.update("UPDATE rate_limit_windows SET window_until = CURRENT_TIMESTAMP - INTERVAL '1' SECOND");
    assertThat(windows.hit(ROUTE, CLIENT)).isEqualTo(Outcome.ALLOWED);
    assertThat(hits()).contains(1);
  }

  @Test
  void countsStopOneAboveTheLimit() {
    RateLimitWindows windows = instance();
    for (int i = 0; i < 20; i++)
      windows.hit(ROUTE, CLIENT);
    assertThat(hits()).containsExactly(6);
  }

  @Test
  void groupsAnIpv6ClientByItsSlash64() {
    RateLimitWindows windows = instance();
    for (int i = 0; i < 5; i++)
      assertThat(windows.hit(ROUTE, "2001:db8:1:2::" + Integer.toHexString(i + 1))).isEqualTo(Outcome.ALLOWED);
    assertThat(windows.hit(ROUTE, "2001:db8:1:2:ffff::9")).isEqualTo(Outcome.LIMITED);
    assertThat(windows.hit(ROUTE, "2001:db8:1:3::1")).isEqualTo(Outcome.ALLOWED);
  }

  @Test
  void twoInstancesShareOneWindowAndARestartKeepsIt() {
    RateLimitWindows first = instance();
    RateLimitWindows second = instance();
    assertThat(first.hit(ROUTE, CLIENT)).isEqualTo(Outcome.ALLOWED);
    assertThat(second.hit(ROUTE, CLIENT)).isEqualTo(Outcome.ALLOWED);
    assertThat(first.hit(ROUTE, CLIENT)).isEqualTo(Outcome.ALLOWED);
    assertThat(second.hit(ROUTE, CLIENT)).isEqualTo(Outcome.ALLOWED);

    RateLimitWindows restarted = instance();
    assertThat(restarted.hit(ROUTE, CLIENT)).isEqualTo(Outcome.ALLOWED);
    assertThat(restarted.hit(ROUTE, CLIENT)).isEqualTo(Outcome.LIMITED);
    assertThat(first.hit(ROUTE, CLIENT)).isEqualTo(Outcome.LIMITED);
  }

  @Test
  void concurrentRequestsOnTwoInstancesAdmitExactlyTheLimit() throws Exception {
    properties.setLimit(40);
    List<RateLimitWindows> instances = List.of(instance(), instance());
    int threads = 2 * LimiterPool.MAX_CONNECTIONS;
    int perThread = 25;
    CyclicBarrier start = new CyclicBarrier(threads);
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      List<Future<int[]>> results = new ArrayList<>();
      for (int t = 0; t < threads; t++) {
        RateLimitWindows windows = instances.get(t % 2);
        results.add(pool.submit(() -> {
          start.await();
          int[] outcomes = new int[Outcome.values().length];
          for (int i = 0; i < perThread; i++)
            outcomes[windows.hit(ROUTE, CLIENT).ordinal()]++;
          return outcomes;
        }));
      }
      int[] total = new int[Outcome.values().length];
      for (Future<int[]> result : results) {
        int[] outcomes = result.get(30, TimeUnit.SECONDS);
        for (int i = 0; i < total.length; i++)
          total[i] += outcomes[i];
      }
      assertThat(total[Outcome.UNAVAILABLE.ordinal()]).isZero();
      assertThat(total[Outcome.ALLOWED.ordinal()]).isEqualTo(40);
      assertThat(total[Outcome.LIMITED.ordinal()]).isEqualTo(threads * perThread - 40);
    } finally {
      pool.shutdownNow();
    }
  }

  @Test
  void aFullTableRefusesNewKeysAndNeverEvictsAnUnexpiredWindow() {
    properties.setMaxEntries(2);
    RateLimitWindows windows = instance();
    assertThat(windows.hit(ROUTE, "198.51.100.1")).isEqualTo(Outcome.ALLOWED);
    assertThat(windows.hit(ROUTE, "198.51.100.2")).isEqualTo(Outcome.ALLOWED);
    windows.refreshCount();

    assertThat(windows.hit(ROUTE, "198.51.100.3")).isEqualTo(Outcome.FULL);
    // Windows already in the table keep counting.
    assertThat(windows.hit(ROUTE, "198.51.100.1")).isEqualTo(Outcome.ALLOWED);
    assertThat(hits()).containsExactlyInAnyOrder(2, 1);

    // Once one window has ended, a new key takes its place; the unexpired window stays.
    jdbc.update("UPDATE rate_limit_windows SET window_until = CURRENT_TIMESTAMP - INTERVAL '1' SECOND WHERE hits = 1");
    assertThat(windows.hit(ROUTE, "198.51.100.3")).isEqualTo(Outcome.ALLOWED);
    assertThat(hits()).containsExactlyInAnyOrder(2, 1);
    assertThat(windows.hit(ROUTE, "198.51.100.1")).isEqualTo(Outcome.ALLOWED);
    assertThat(hits()).containsExactlyInAnyOrder(3, 1);
  }

  @Test
  void aFullTablePrunesAtMostOncePerSpacing() {
    properties.setMaxEntries(2);
    RateLimitWindows windows = new RateLimitWindows(pool(), key, properties, Duration.ofHours(1));
    windows.hit(ROUTE, "198.51.100.1");
    windows.hit(ROUTE, "198.51.100.2");
    windows.refreshCount();
    // The first new key prunes, finds nothing expired and is refused.
    assertThat(windows.hit(ROUTE, "198.51.100.3")).isEqualTo(Outcome.FULL);

    // Within the spacing a second new key does not prune again, so the ended window still blocks it.
    jdbc.update("UPDATE rate_limit_windows SET window_until = CURRENT_TIMESTAMP - INTERVAL '1' SECOND");
    assertThat(windows.hit(ROUTE, "198.51.100.4")).isEqualTo(Outcome.FULL);
    assertThat(hits()).hasSize(2);
  }

  @Test
  void aBusyLimiterPoolRefusesInsteadOfLettingRequestsThrough() throws Exception {
    LimiterPool limiter = pool();
    RateLimitWindows windows = new RateLimitWindows(limiter, key, properties, Duration.ZERO);
    assertThat(windows.hit(ROUTE, CLIENT)).isEqualTo(Outcome.ALLOWED);
    List<Connection> held = new ArrayList<>();
    try {
      for (int i = 0; i < LimiterPool.MAX_CONNECTIONS; i++)
        held.add(limiter.dataSource().getConnection());
      long started = System.nanoTime();
      assertThat(windows.hit(ROUTE, CLIENT)).isEqualTo(Outcome.UNAVAILABLE);
      assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(3));
    } finally {
      for (Connection connection : held)
        connection.close();
    }
    assertThat(windows.hit(ROUTE, CLIENT)).isEqualTo(Outcome.ALLOWED);
    assertThat(hits()).containsExactly(2);
  }

  @Test
  void removesOnlyExpiredWindows() {
    RateLimitWindows windows = instance();
    windows.hit(ROUTE, "198.51.100.1");
    windows.hit(ROUTE, "198.51.100.2");
    windows.hit(ROUTE, "198.51.100.2");
    jdbc.update("UPDATE rate_limit_windows SET window_until = CURRENT_TIMESTAMP - INTERVAL '1' SECOND WHERE hits = 1");

    assertThat(windows.removeExpired(RateLimitMaintenance.CLEANUP_BATCHES)).isEqualTo(1);
    assertThat(hits()).containsExactly(2);
  }

  @Test
  void storesNeitherTheClientNorTheRoute() {
    RateLimitWindows windows = instance();
    windows.hit(ROUTE, "2001:db8:7:7::1");
    windows.hit(ROUTE, CLIENT);
    List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM rate_limit_windows");
    assertThat(rows).hasSize(2);
    for (Map<String, Object> row : rows) {
      assertThat(row.keySet()).extracting(String::toLowerCase).containsExactlyInAnyOrder("window_key", "hits",
        "window_until");
      byte[] windowKey = (byte[]) row.entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase("window_key"))
        .findFirst().orElseThrow().getValue();
      assertThat(windowKey).hasSize(32);
      String text = new String(windowKey, StandardCharsets.ISO_8859_1);
      assertThat(text).doesNotContain("198.51", "2001:db8", "login");
    }
  }

  RateLimitWindows instance() {
    return new RateLimitWindows(pool(), key, properties, Duration.ZERO);
  }

  private LimiterPool pool() {
    HikariConfig database = database();
    HikariConfig settings = new HikariConfig();
    settings.setJdbcUrl(database.getJdbcUrl());
    settings.setUsername(database.getUsername());
    settings.setPassword(database.getPassword());
    LimiterPool pool = new LimiterPool(settings);
    pools.add(pool);
    return pool;
  }

  List<Integer> hits() {
    return jdbc.queryForList("SELECT hits FROM rate_limit_windows", Integer.class);
  }
}
