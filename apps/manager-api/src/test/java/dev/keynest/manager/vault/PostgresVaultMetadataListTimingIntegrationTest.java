package dev.keynest.manager.vault;

import static org.assertj.core.api.Assertions.assertThat;

import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.auth.UserAccountRepository;
import dev.keynest.manager.testing.TestAccounts;
import dev.keynest.manager.testing.TestStateDirectories;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * ADR-0035 §4 on PostgreSQL: the Vault list opens every matching item's sealed metadata to search and order it. This
 * measures one owner with 10,000 items and prints the times; the ADR's budget is about 200 ms for a list page. It also
 * checks that the in-memory search finds what PostgreSQL's {@code lower(...) LIKE} found, non-ASCII labels included.
 */
@SpringBootTest(properties = {"keynest.vault.anchor.enabled=false", "keynest.rate-limit.enabled=false"})
@Testcontainers(disabledWithoutDocker = true)
class PostgresVaultMetadataListTimingIntegrationTest {
  private static final int ITEMS = 10_000;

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
  VaultQueryService queries;
  @Autowired
  UserAccountRepository users;
  @Autowired
  EntityManager em;
  @Autowired
  PlatformTransactionManager transactions;
  @Autowired
  JdbcTemplate jdbc;

  @Test
  void aListPageOfTenThousandSealedItems() {
    UserAccount owner = users.save(TestAccounts.account(UUID.randomUUID(),
      "timing-" + UUID.randomUUID() + "@example.test", "fixture-hash", Instant.now()));
    seed(owner, ITEMS);
    assertThat(
      jdbc.queryForObject("SELECT COUNT(*) FROM vault_items WHERE user_id = ? AND metadata_envelope IS NOT NULL",
        Long.class, owner.getId()))
      .isEqualTo(ITEMS);

    var firstPage = new VaultQueryService.SearchRequest(0, 25, null, null, null, null, null);
    var search = new VaultQueryService.SearchRequest(0, 25, "item 12", null, null, null, null);
    var byExpiry = new VaultQueryService.SearchRequest(0, 25, null, null, null, "expiry", null);
    for (int warm = 0; warm < 3; warm++)
      queries.search(owner, firstPage);
    long list = median(() -> queries.search(owner, firstPage));
    long found = median(() -> queries.search(owner, search));
    long expiry = median(() -> queries.search(owner, byExpiry));
    long overview = median(() -> queries.overview(owner));
    System.out.printf(Locale.ROOT,
      "ADR-0035 list timing, %d sealed items on PostgreSQL: first page %d ms, search %d ms, sort by expiry %d ms, "
        + "overview %d ms (median of 7)%n",
      ITEMS, list, found, expiry, overview);
    assertThat(queries.search(owner, firstPage).totalMatches()).isEqualTo(ITEMS);
    assertThat(queries.search(owner, search).totalMatches()).isPositive();
    // A sanity bound for a shared CI machine; the ADR's budget is about 200 ms and the PR records the times.
    assertThat(list).isLessThan(5_000);
  }

  @Test
  void theInMemorySearchMatchesWhatPostgresMatched() {
    UserAccount owner = users.save(TestAccounts.account(UUID.randomUUID(),
      "parity-" + UUID.randomUUID() + "@example.test", "fixture-hash", Instant.now()));
    List<String> labels = List.of("Émile Zola", "émile", "Straße", "STRASSE", "İstanbul", "istanbul", "Ölçek", "ÇAĞRI",
      "Ünïcödé", "東京 Bank", "100% sure", "under_score");
    Map<String, UUID> created = new java.util.LinkedHashMap<>();
    int index = 0;
    for (String label : labels) {
      created.put(label, vault.create(owner, new VaultService.CreateVaultItemRequest(label,
        "https://x" + index + ".example", "user" + index, null, true, null, null, 14)).id());
      index++;
    }
    for (String query : List.of("émile", "ÉMILE", "straße", "strasse", "istanbul", "öl", "çağ", "ÜNÏ", "東京", "%", "_",
      "e")) {
      String folded = query.strip().toLowerCase(Locale.ROOT);
      String pattern = "%" + folded.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
      List<UUID> expected = created.entrySet().stream()
        .filter(entry -> Boolean.TRUE
          .equals(jdbc.queryForObject("SELECT LOWER(?) LIKE ? ESCAPE '!'", Boolean.class, entry.getKey(), pattern)))
        .map(Map.Entry::getValue).sorted().toList();
      var found = queries.search(owner, new VaultQueryService.SearchRequest(0, 50, query, "label", null, null, null));
      assertThat(found.items().stream().map(VaultMetadata::id).sorted().toList()).as(query)
        .containsExactlyElementsOf(expected);
    }
  }

  private void seed(UserAccount owner, int count) {
    Random random = new Random(35);
    Instant now = Instant.now();
    TransactionTemplate transaction = new TransactionTemplate(transactions);
    for (int start = 0; start < count; start += 500) {
      int from = start;
      transaction.executeWithoutResult(status -> {
        for (int i = from; i < Math.min(count, from + 500); i++) {
          UUID id = UUID.randomUUID();
          String label = "Item " + i + " " + Long.toString(random.nextLong() & Long.MAX_VALUE, 36);
          String url = "https://site" + random.nextInt(2000) + ".example/login";
          String username = "user" + i + "@example.test";
          VaultItemMetadata details = new VaultItemMetadata(label, url, username, null, "keynest.default.v1");
          VaultService.Sealed sealed = vault.sealPassword("aB2#seed" + i + "C3$deF4%", details, owner.getId(), id, 1);
          Instant expires = random.nextBoolean() ? now.plusSeconds(86_400L * random.nextInt(400)) : null;
          VaultItem item = new VaultItem(id, owner.getId(), label, url, username, sealed.envelope(),
            "keynest.default.v1", sealed.aadVersion(), expires, now, 14, now, now);
          VaultService.store(item, sealed);
          em.persist(item);
        }
        em.flush();
        em.clear();
      });
    }
  }

  private static long median(Runnable run) {
    long[] times = new long[7];
    for (int i = 0; i < times.length; i++) {
      long started = System.nanoTime();
      run.run();
      times[i] = (System.nanoTime() - started) / 1_000_000;
    }
    Arrays.sort(times);
    return times[times.length / 2];
  }
}
