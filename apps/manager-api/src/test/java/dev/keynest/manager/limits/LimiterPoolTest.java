package dev.keynest.manager.limits;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariConfig;
import dev.keynest.manager.config.RateLimitProperties;
import dev.keynest.manager.keyring.LimitsKey;
import dev.keynest.manager.keyring.LimitsKeys;
import dev.keynest.manager.limits.RateLimitWindows.Outcome;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** ADR-0027 §1: the limiter pool's own behaviour, without a database. */
class LimiterPoolTest {
  @Test
  void theDialectComesFromTheJdbcUrl() {
    assertThat(new LimiterPool(settings("jdbc:postgresql://127.0.0.1:5432/keynest")).postgres()).isTrue();
    assertThat(new LimiterPool(settings("jdbc:h2:mem:x;MODE=PostgreSQL")).postgres()).isFalse();
  }

  @Test
  void aPoolWithoutAJdbcUrlIsRefused() {
    assertThatThrownBy(() -> new LimiterPool(new HikariConfig())).isInstanceOf(IllegalStateException.class)
      .hasMessage("limiter pool refused: the application pool has no JDBC URL");
  }

  @Test
  void aClosedPoolRefuses() {
    LimiterPool pool = new LimiterPool(settings("jdbc:h2:mem:closed;MODE=PostgreSQL"));
    pool.close();
    assertThatThrownBy(pool::jdbc).isInstanceOf(IllegalStateException.class).hasMessage("limiter pool closed");
  }

  @Test
  void theFirstRequestsToAnUnreachableDatabaseAreRefusedWithoutQueueing() throws Exception {
    int port;
    try (ServerSocket free = new ServerSocket(0)) {
      port = free.getLocalPort();
    }
    LimiterPool pool = new LimiterPool(settings("jdbc:postgresql://127.0.0.1:" + port + "/keynest"));
    LimitsKey key = LimitsKeys.random();
    RateLimitWindows windows = new RateLimitWindows(pool, key, new RateLimitProperties(), Duration.ZERO);
    int threads = 8;
    CyclicBarrier start = new CyclicBarrier(threads);
    ExecutorService executor = Executors.newFixedThreadPool(threads);
    try {
      List<Future<Outcome>> results = new ArrayList<>();
      for (int t = 0; t < threads; t++)
        results.add(executor.submit(() -> {
          start.await();
          long started = System.nanoTime();
          Outcome outcome = windows.hit("/api/v1/auth/login", "198.51.100.7");
          // Each request waits at most the connection timeout, not behind the other requests.
          assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(1500));
          return outcome;
        }));
      for (Future<Outcome> result : results)
        assertThat(result.get(10, TimeUnit.SECONDS)).isEqualTo(Outcome.UNAVAILABLE);
    } finally {
      executor.shutdownNow();
      pool.close();
      key.close();
    }
  }

  private static HikariConfig settings(String url) {
    HikariConfig settings = new HikariConfig();
    settings.setJdbcUrl(url);
    settings.setUsername("keynest");
    settings.setPassword("disposable_test");
    return settings;
  }
}
