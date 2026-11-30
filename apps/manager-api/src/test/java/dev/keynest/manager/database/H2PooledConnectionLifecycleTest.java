package dev.keynest.manager.database;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.zaxxer.hikari.HikariDataSource;
import dev.keynest.manager.auth.AccountVerificationService;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.verification.VerificationMail;
import dev.keynest.manager.auth.verification.VerificationStore;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** Quiescent, running Manager: force physical retirement without waiting for the lifetime timer. */
@SpringBootTest(properties = {
  "spring.datasource.url=jdbc:h2:mem:pooled-lifecycle;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
  "keynest.tools.demo.enabled=false"})
class H2PooledConnectionLifecycleTest {
  @Autowired
  HikariDataSource source;
  @Autowired
  AccountVerificationService app;
  @Autowired
  AuthService auth;
  @Autowired
  VerificationStore store;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  Flyway migrations;
  @MockitoBean
  VerificationMail mail;

  @Test
  void liveManagerCompletesQueuedSignupAndNewOwnerProofWritesAfterPhysicalRetirement() throws Exception {
    when(mail.readiness()).thenReturn(VerificationMail.Readiness.READY);
    String email = "pool-" + UUID.randomUUID() + "@example.invalid";
    String password = UUID.randomUUID() + "Aa1!";
    assertThat(app.requestSignup(email, "lifecycle-client")).isEqualTo(VerificationStore.Admission.ACCEPTED);
    int history = jdbc.queryForObject("SELECT COUNT(*) FROM flyway_schema_history WHERE success = TRUE", Integer.class);
    H2ConnectionLifecycleTest.retire(source);
    migrations.validate();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM flyway_schema_history WHERE success = TRUE", Integer.class))
      .isEqualTo(history);
    try (var delivery = store.claimNext().orElseThrow()) {
      AtomicReference<char[]> proof = new AtomicReference<>();
      delivery.useToken(value -> proof.set(value.clone()));
      app.activate(proof.get(), password.toCharArray());
      assertThat(zero(proof.get())).isTrue();
    }
    assertThat(auth.login(email, password).email().equals(email)).isTrue();
    H2ConnectionLifecycleTest.retire(source);
    H2ConnectionLifecycleTest.exerciseVerification(source);
  }

  private static boolean zero(char[] value) {
    for (char c : value)
      if (c != 0)
        return false;
    return true;
  }
}
