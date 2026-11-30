package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.keynest.manager.auth.AuthenticatedSessionResolver;
import dev.keynest.manager.auth.SessionTokenDigest;
import dev.keynest.manager.auth.SessionTransport;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

@ExtendWith(OutputCaptureExtension.class)
class AuthenticatedSessionResolverFailureTest {
  @Test
  void malformedInternalLookupRefusesBeforeAnyDatabaseOrTransactionWork() {
    var source = mock(DataSource.class);
    var manager = mock(PlatformTransactionManager.class);
    var resolver = new AuthenticatedSessionResolver(source, manager, Clock.systemUTC());
    String digest = SessionTokenDigest.digest(AuthenticatedSessionResolverContract.token());
    for (String invalid : new String[]{null, "", digest.substring(1), digest + "0", "G".repeat(64), "A".repeat(64)}) {
      boolean refused = false;
      try {
        resolver.resolve(invalid, SessionTransport.BEARER);
      } catch (IllegalArgumentException failure) {
        refused = "Invalid session lookup".equals(failure.getMessage()) && failure.getCause() == null;
      }
      assertThat(refused).isTrue();
    }
    boolean refused = false;
    try {
      resolver.resolve(digest, null);
    } catch (IllegalArgumentException failure) {
      refused = "Invalid session lookup".equals(failure.getMessage());
    }
    assertThat(refused).isTrue();
    verifyNoInteractions(source, manager);
  }

  @Test
  void bootstrapAbsenceAndAmbiguousParsingNeverReachTheSessionLookup() {
    var resolver = mock(AuthenticatedSessionResolver.class);
    String raw = AuthenticatedSessionResolverContract.token();
    var bootstrap = BrowserCredentialParser.parse(List.of(),
      List.of(BrowserCredentialParser.BOOTSTRAP_COOKIE + "=" + raw));
    assertThat(BrowserSessionResolver.resolve(bootstrap.orElseThrow(), resolver).isEmpty()).isTrue();
    assertThat(BrowserSessionResolver.resolve(null, resolver).isEmpty()).isTrue();
    boolean refused = false;
    try {
      BrowserCredentialParser.parse(List.of("Bearer " + raw),
        List.of(BrowserCredentialParser.SESSION_COOKIE + "=" + raw));
    } catch (IllegalArgumentException expected) {
      refused = true;
    }
    assertThat(refused).isTrue();
    assertThat(org.mockito.Mockito.mockingDetails(resolver).getInvocations().isEmpty()).isTrue();
  }

  @Test
  void acquisitionSqlAndMappingFailuresExposeOnlyFixedUnavailableWithoutCauseOrSensitiveTrace(CapturedOutput output)
    throws Exception {
    String privateMarker = AuthenticatedSessionResolverContract.token();
    var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("org.springframework.jdbc");
    var previous = logger.getLevel();
    var transactions = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory
      .getLogger("org.springframework.transaction");
    var previousTransactions = transactions.getLevel();
    logger.setLevel(ch.qos.logback.classic.Level.TRACE);
    transactions.setLevel(ch.qos.logback.classic.Level.TRACE);
    try {
      for (int stage = 0; stage < 4; stage++) {
        var source = mock(DataSource.class);
        var manager = transactionManager();
        var db = mock(Connection.class);
        var query = mock(PreparedStatement.class);
        var rows = mock(ResultSet.class);
        when(source.getConnection()).thenReturn(db);
        when(db.prepareStatement(anyString())).thenReturn(query);
        when(query.executeQuery()).thenReturn(rows);
        if (stage == 0)
          when(source.getConnection()).thenThrow(new SQLException(privateMarker));
        if (stage == 1)
          when(db.prepareStatement(anyString())).thenThrow(new SQLException(privateMarker));
        if (stage == 2)
          when(query.executeQuery()).thenThrow(new SQLException(privateMarker));
        if (stage == 3)
          when(rows.next()).thenThrow(new IllegalStateException(privateMarker));
        var resolver = new AuthenticatedSessionResolver(source, manager, Clock.systemUTC());
        assertThat(
          fixedUnavailable(() -> resolver.resolve(SessionTokenDigest.digest(privateMarker), SessionTransport.BEARER)))
          .isTrue();
      }
      assertThat(!output.getAll().contains(privateMarker)).isTrue();
    } finally {
      logger.setLevel(previous);
      transactions.setLevel(previousTransactions);
    }
  }

  @Test
  void commitFailureDiscardsAnOtherwiseValidSnapshotAndItsDiagnosticCause(CapturedOutput output) throws Exception {
    String privateMarker = AuthenticatedSessionResolverContract.token();
    var source = mock(DataSource.class);
    var manager = transactionManager();
    var db = mock(Connection.class);
    var query = mock(PreparedStatement.class);
    var rows = mock(ResultSet.class);
    when(source.getConnection()).thenReturn(db);
    when(db.prepareStatement(anyString())).thenReturn(query);
    when(query.executeQuery()).thenReturn(rows);
    when(rows.next()).thenReturn(true, false);
    when(rows.getObject("user_id", UUID.class)).thenReturn(UUID.randomUUID());
    when(rows.getObject("expires_at", OffsetDateTime.class)).thenReturn(OffsetDateTime.now().plusMinutes(1));
    doThrow(new IllegalStateException(privateMarker)).when(manager).commit(any(TransactionStatus.class));
    var resolver = new AuthenticatedSessionResolver(source, manager, Clock.systemUTC());
    assertThat(
      fixedUnavailable(() -> resolver.resolve(SessionTokenDigest.digest(privateMarker), SessionTransport.BEARER)))
      .isTrue();
    assertThat(!output.getAll().contains(privateMarker)).isTrue();
  }

  @Test
  void statementBudgetCapsLongTransactionsAndPreservesShorterRemainders() throws Exception {
    for (int budget : new int[]{10, 2}) {
      var source = mock(DataSource.class);
      var db = mock(Connection.class);
      var query = mock(PreparedStatement.class);
      var rows = mock(ResultSet.class);
      var applied = new java.util.concurrent.atomic.AtomicInteger();
      when(db.prepareStatement(anyString())).thenReturn(query);
      when(query.executeQuery()).thenReturn(rows);
      org.mockito.Mockito.doAnswer(call -> {
        applied.set(call.getArgument(0));
        return null;
      }).when(query).setQueryTimeout(org.mockito.ArgumentMatchers.anyInt());
      when(query.getQueryTimeout()).thenAnswer(call -> applied.get());
      var holder = new org.springframework.jdbc.datasource.ConnectionHolder(db);
      holder.setTimeoutInSeconds(budget);
      org.springframework.transaction.support.TransactionSynchronizationManager.bindResource(source, holder);
      try {
        var resolver = new AuthenticatedSessionResolver(source, transactionManager(), Clock.systemUTC());
        assertThat(resolver
          .resolve(SessionTokenDigest.digest(AuthenticatedSessionResolverContract.token()), SessionTransport.BEARER)
          .isEmpty()).isTrue();
        assertThat(applied.get() > 0 && applied.get() <= Math.min(5, budget)).isTrue();
        if (budget == 10)
          assertThat(applied.get()).isEqualTo(5);
      } finally {
        org.springframework.transaction.support.TransactionSynchronizationManager.unbindResourceIfPossible(source);
      }
    }
  }

  private static PlatformTransactionManager transactionManager() {
    var manager = mock(PlatformTransactionManager.class);
    when(manager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
    return manager;
  }
  private static boolean fixedUnavailable(Runnable work) {
    try {
      work.run();
      return false;
    } catch (RuntimeException failure) {
      return failure instanceof AuthenticatedSessionResolver.Unavailable
        && "Session lookup unavailable".equals(failure.getMessage()) && failure.getCause() == null
        && failure.getSuppressed().length == 0;
    }
  }
}
