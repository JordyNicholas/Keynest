package dev.keynest.manager.migration;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The H2 form of the operator steps for a lost second factor (ADR-0029 §5), run as the operator guide runs it. */
class H2SecondFactorRecoveryTest {
  /** The check query of docs/operators/second-factor.md, word for word. */
  private static final String CHECK = "SELECT (SELECT COUNT(*) FROM users WHERE LOWER(email) = LOWER(@owner_email)) AS accounts, "
    + "(SELECT COUNT(*) FROM account_second_factor f JOIN users u ON u.id = f.owner_id "
    + "WHERE LOWER(u.email) = LOWER(@owner_email)) AS second_factor_rows";
  private String url;

  @BeforeEach
  void migrate() {
    url = "jdbc:h2:mem:second-factor-recovery-" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    Flyway.configure().dataSource(url, "sa", "").locations("classpath:db/migration").load().migrate();
  }

  @Test
  void removesOnlyThatOwnersSecondFactorAndSessionsWhateverTheAddressCase() throws Exception {
    try (Connection db = DriverManager.getConnection(url, "sa", "")) {
      UUID owner = SecondFactorRecoveryFixture.owner(db, "Lost.Phone@example.invalid", true);
      UUID other = SecondFactorRecoveryFixture.owner(db, "other@example.invalid", true);
      int[] result = run(db, "lost.phone@EXAMPLE.invalid");
      assertThat(result).containsExactly(1, 0);
      assertThat(SecondFactorRecoveryFixture.rows(db, owner)).containsExactly(SecondFactorRecoveryFixture.removed());
      assertThat(SecondFactorRecoveryFixture.rows(db, other)).containsExactly(SecondFactorRecoveryFixture.seeded());
      assertThat(SecondFactorRecoveryFixture.users(db)).isEqualTo(2);
    }
  }

  @Test
  void anAddressThatMatchesNoAccountChangesNothingAndSaysSo() throws Exception {
    try (Connection db = DriverManager.getConnection(url, "sa", "")) {
      UUID owner = SecondFactorRecoveryFixture.owner(db, "kept@example.invalid", true);
      assertThat(run(db, "typo@example.invalid")).containsExactly(0, 0);
      assertThat(SecondFactorRecoveryFixture.rows(db, owner)).containsExactly(SecondFactorRecoveryFixture.seeded());
    }
  }

  /** Sets the address variable, runs the reviewed script, then the guide's check (accounts, second-factor rows). */
  private static int[] run(Connection db, String email) throws Exception {
    try (var sql = db.prepareStatement("SET @owner_email = ?")) {
      sql.setString(1, email);
      sql.execute();
    }
    try (var sql = db.createStatement()) {
      sql.execute("RUNSCRIPT FROM 'classpath:/recovery/remove-second-factor-h2.sql'");
    }
    try (var sql = db.createStatement(); var row = sql.executeQuery(CHECK)) {
      row.next();
      return new int[] { row.getInt(1), row.getInt(2) };
    }
  }
}
