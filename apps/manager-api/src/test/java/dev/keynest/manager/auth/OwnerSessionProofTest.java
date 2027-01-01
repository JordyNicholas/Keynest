package dev.keynest.manager.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import dev.keynest.manager.config.LoginThrottleProperties;
import dev.keynest.manager.limits.LoginLimiterHarness;
import dev.keynest.manager.security.PasswordHashingService;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.web.server.ResponseStatusException;

class OwnerSessionProofTest {
  @Test
  void privateHasherAndCallbackDiagnosticsAreSanitizedAndBuffersCleared() throws Exception {
    for (boolean callbackFailure : new boolean[]{false, true}) {
      var source = readableSource();
      var passwords = mock(PasswordHashingService.class);
      if (callbackFailure)
        when(passwords.verifyAndClear(any(), any(), anyString())).thenReturn(true);
      else
        when(passwords.verifyAndClear(any(), any(), anyString()))
          .thenThrow(new IllegalStateException(UUID.randomUUID().toString()));
      var proof = new OwnerSessionProof(source, passwords, attempts(), manager(), Clock.systemUTC());
      char[] candidate = UUID.randomUUID().toString().toCharArray();
      var session = acting();
      boolean fixed = false;
      try {
        proof.verify(session, candidate, hash -> {
          throw new IllegalStateException(UUID.randomUUID().toString());
        });
      } catch (RuntimeException failure) {
        fixed = "Owner session proof unavailable".equals(failure.getMessage()) && failure.getCause() == null;
      }
      assertThat(fixed && cleared(candidate)).isTrue();
      var work = org.mockito.ArgumentCaptor.forClass(PasswordHashingService.Work.class);
      org.mockito.Mockito.verify(passwords).verifyAndClear(work.capture(), any(), anyString());
      assertThat(work.getValue().kind()).isEqualTo(PasswordHashingService.Kind.OWNER);
      assertThat(work.getValue().ownerId()).isEqualTo(session.ownerId());
    }
  }

  @Test
  void connectionDiagnosticsAreRemovedBeforeRollbackAndInputIsCleared() throws Exception {
    var source = mock(DataSource.class);
    when(source.getConnection()).thenThrow(new SQLException(UUID.randomUUID().toString()));
    var passwords = mock(PasswordHashingService.class);
    var proof = new OwnerSessionProof(source, passwords, attempts(), manager(), Clock.systemUTC());
    char[] candidate = UUID.randomUUID().toString().toCharArray();
    var callbacks = new AtomicInteger();
    boolean fixed = false;
    try {
      proof.verify(acting(), candidate, hash -> callbacks.incrementAndGet());
    } catch (RuntimeException failure) {
      fixed = "Owner session proof unavailable".equals(failure.getMessage()) && failure.getCause() == null;
    }
    assertThat(fixed && cleared(candidate) && callbacks.get() == 0).isTrue();
    assertThat(org.mockito.Mockito.mockingDetails(passwords).getInvocations().isEmpty()).isTrue();
  }

  @Test
  void typedProofUsesTheExistingGlobalHashingBudgetAndClearsOnCapacityRefusal() throws Exception {
    var source = mock(DataSource.class);
    var db = mock(Connection.class);
    var query = mock(PreparedStatement.class);
    var row = mock(ResultSet.class);
    when(source.getConnection()).thenReturn(db);
    when(db.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
    when(db.prepareStatement(anyString())).thenReturn(query);
    when(query.executeQuery()).thenReturn(row);
    when(row.next()).thenReturn(true, false);
    when(row.getString("password_hash")).thenReturn("stored-hash");
    when(row.getObject("expires_at", OffsetDateTime.class)).thenReturn(OffsetDateTime.now().plusMinutes(5));
    var hasher = mock(dev.keynest.seal.PasswordHasher.class);
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    when(hasher.verifyPassword(any(char[].class), anyString())).thenAnswer(call -> {
      entered.countDown();
      if (!release.await(10, TimeUnit.SECONDS))
        throw new IllegalStateException("Coordination timed out");
      return true;
    });
    var passwords = new PasswordHashingService(hasher, 1);
    var proof = new OwnerSessionProof(source, passwords, attempts(), manager(), Clock.systemUTC());
    try (var worker = Executors.newSingleThreadExecutor()) {
      var occupied = worker
        .submit(() -> passwords.verifyAndClear(dev.keynest.manager.security.PasswordHashingService.Work.startup(),
          "synthetic first proof".toCharArray(), "stored-hash"));
      try {
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        char[] candidate = UUID.randomUUID().toString().toCharArray();
        var callbacks = new AtomicInteger();
        boolean unavailable = false;
        try {
          proof.verify(acting(), candidate, hash -> callbacks.incrementAndGet());
        } catch (ResponseStatusException refusal) {
          unavailable = refusal.getStatusCode().value() == 503
            && "password operations are busy".equals(refusal.getReason());
        }
        assertThat(unavailable && callbacks.get() == 0 && cleared(candidate)).isTrue();
      } finally {
        release.countDown();
      }
      assertThat(occupied.get(10, TimeUnit.SECONDS)).isTrue();
    }
  }

  /** Too many wrong passwords: refused before the password is checked, and the buffer still cleared. */
  @Test
  void aLimitedSessionIsRefusedBeforeThePasswordIsChecked() throws Exception {
    var passwords = mock(PasswordHashingService.class);
    var attempts = attempts();
    var session = acting();
    for (int i = 0; i < 5; i++)
      try (var attempt = attempts.beginSessionPassword(session.digest())) {
        attempt.failed();
      }
    var proof = new OwnerSessionProof(readableSource(), passwords, attempts, manager(), Clock.systemUTC());
    char[] candidate = UUID.randomUUID().toString().toCharArray();
    int status = 0;
    try {
      proof.verify(session, candidate, hash -> hash);
    } catch (ResponseStatusException refused) {
      status = refused.getStatusCode().value();
    }
    assertThat(status).isEqualTo(429);
    assertThat(cleared(candidate)).isTrue();
    org.mockito.Mockito.verifyNoInteractions(passwords);
  }

  private static LoginAttemptLimiter attempts() {
    return LoginLimiterHarness.limiter(new LoginThrottleProperties());
  }
  private static PlatformTransactionManager manager() {
    var manager = mock(PlatformTransactionManager.class);
    when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
    return manager;
  }
  private static DataSource readableSource() throws SQLException {
    var source = mock(DataSource.class);
    var db = mock(Connection.class);
    var query = mock(PreparedStatement.class);
    var row = mock(ResultSet.class);
    when(source.getConnection()).thenReturn(db);
    when(db.getTransactionIsolation()).thenReturn(Connection.TRANSACTION_READ_COMMITTED);
    when(db.prepareStatement(anyString())).thenReturn(query);
    when(query.executeQuery()).thenReturn(row);
    when(row.next()).thenReturn(true, false);
    when(row.getString("password_hash")).thenReturn("stored-hash");
    when(row.getObject("expires_at", OffsetDateTime.class)).thenReturn(OffsetDateTime.now().plusMinutes(5));
    return source;
  }
  private static AuthenticatedSession acting() {
    return new AuthenticatedSession(UUID.randomUUID(), SessionTokenDigest.digest(UUID.randomUUID().toString()),
      Instant.now().plusSeconds(300), SessionTransport.BROWSER_COOKIE);
  }
  private static boolean cleared(char[] value) {
    return Arrays.equals(value, new char[value.length]);
  }
}
