package dev.keynest.manager.api;

import dev.keynest.manager.http.ApiPaths;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import dev.keynest.manager.auth.AuthenticatedSession;
import dev.keynest.manager.auth.AuthenticatedSessionResolver;
import dev.keynest.manager.auth.AuthSession;
import dev.keynest.manager.auth.SessionTokenDigest;
import dev.keynest.manager.auth.SessionTransport;
import jakarta.persistence.EntityManager;
import java.io.ByteArrayOutputStream;
import java.io.NotSerializableException;
import java.io.ObjectOutputStream;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

@ExtendWith(OutputCaptureExtension.class)
@AutoConfigureMockMvc(print = MockMvcPrint.NONE)
abstract class AuthenticatedSessionResolverContract {
  @Autowired
  DataSource source;
  @Autowired
  PlatformTransactionManager manager;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  EntityManager em;
  @Autowired
  MockMvc http;
  MutableClock clock;
  AuthenticatedSessionResolver resolver;

  @BeforeEach
  void disposableState() {
    for (String table : new String[]{"browser_csrf_sessions", "browser_csrf_bootstraps", "browser_csrf_admissions",
      "browser_csrf_clients", "verification_delivery_jobs", "verification_challenges", "expiry_notification_outbox",
      "vault_items", "auth_sessions", "users"})
      jdbc.update("DELETE FROM " + table);
    clock = new MutableClock();
    resolver = new AuthenticatedSessionResolver(source, manager, clock);
  }

  @Test
  void resolvesImmutableOwnerDigestExpiryAndTransportWithoutAllocatingOrExtendingAuthority() {
    for (SessionTransport transport : SessionTransport.values()) {
      Fixture fixture = seed(transport, false);
      var value = resolve(fixture, transport).orElseThrow();
      assertThat(value.ownerId().equals(fixture.owner) && value.digest().equals(fixture.digest)
        && value.expiresAt().equals(fixture.expiry) && value.transport() == transport).isTrue();
      assertThat(value.toString().equals("AuthenticatedSession[redacted]")).isTrue();
      assertThat(resolve(fixture, transport).orElseThrow().expiresAt().equals(fixture.expiry)).isTrue();
    }
    assertThat(count("auth_sessions")).isEqualTo(2);
    assertThat(count("browser_csrf_sessions") + count("browser_csrf_bootstraps") + count("verification_challenges"))
      .isZero();
  }

  @Test
  void bothCrossTransportReplaysRefuseWithoutFallbackOrMutation() {
    for (SessionTransport actual : SessionTransport.values()) {
      var fixture = seed(actual, false);
      var wrong = actual == SessionTransport.BEARER ? SessionTransport.BROWSER_COOKIE : SessionTransport.BEARER;
      assertThat(resolve(fixture, wrong).isEmpty()).isTrue();
      assertThat(resolve(fixture, actual).isPresent()).isTrue();
    }
    assertThat(count("auth_sessions")).isEqualTo(2);
  }

  @Test
  void absentAndBootstrapCandidatesNeverBecomeAccountAuthorityEvenWithMatchingDigest() {
    var fixture = seed(SessionTransport.BROWSER_COOKIE, false);
    var candidate = BrowserCredentialParser
      .parse(List.of(), List.of(BrowserCredentialParser.BOOTSTRAP_COOKIE + "=" + fixture.raw)).orElseThrow();
    assertThat(BrowserSessionResolver.resolve(candidate, resolver).isEmpty()).isTrue();
    assertThat(BrowserSessionResolver.resolve(null, resolver).isEmpty()).isTrue();
    assertThat(resolve(fixture, SessionTransport.BROWSER_COOKIE).isPresent()).isTrue();
    assertThat(count("auth_sessions")).isEqualTo(1);
  }

  @Test
  void expiryIsAbsoluteAndExactWithoutLeewayOrRenewal() {
    var fixture = seed(SessionTransport.BEARER, false);
    clock.advance(59);
    assertThat(resolve(fixture, SessionTransport.BEARER).isPresent()).isTrue();
    clock.advance(1);
    assertThat(resolve(fixture, SessionTransport.BEARER).isEmpty()).isTrue();
    assertThat(count("auth_sessions")).isEqualTo(1);
  }

  @Test
  void everyLookupObservesCommittedRevocationAndMissingDigests() {
    var fixture = seed(SessionTransport.BEARER, false);
    assertThat(resolve(fixture, SessionTransport.BEARER).isPresent()).isTrue();
    jdbc.update("DELETE FROM auth_sessions WHERE id = ?", fixture.id);
    assertThat(resolve(fixture, SessionTransport.BEARER).isEmpty()).isTrue();
    assertThat(resolver.resolve(SessionTokenDigest.digest(token()), SessionTransport.BEARER).isEmpty()).isTrue();
  }

  @Test
  void eligibleLegacyAndVerifiedOwnersResolveButAnIneligibleCorruptionFixtureDoesNot() {
    var legacy = seed(SessionTransport.BEARER, false);
    var verified = seed(SessionTransport.BEARER, true);
    assertThat(
      resolve(legacy, SessionTransport.BEARER).isPresent() && resolve(verified, SessionTransport.BEARER).isPresent())
      .isTrue();
    // Disposable corruption fixture only: restore this production check in finally, even on assertion failure.
    jdbc.execute("ALTER TABLE users DROP CONSTRAINT ck_users_activation_eligible");
    try {
      jdbc.update("UPDATE users SET legacy_access_granted = FALSE WHERE id = ?", legacy.owner);
      assertThat(resolve(legacy, SessionTransport.BEARER).isEmpty()).isTrue();
      assertThat(resolve(verified, SessionTransport.BEARER).isPresent()).isTrue();
    } finally {
      jdbc.update("UPDATE users SET legacy_access_granted = TRUE WHERE id = ?", legacy.owner);
      jdbc.execute(
        "ALTER TABLE users ADD CONSTRAINT ck_users_activation_eligible CHECK (email_verified_at IS NOT NULL OR legacy_access_granted)");
    }
  }

  @Test
  void staleJpaIdentityCannotHideACommittedTransportChange() {
    var fixture = seed(SessionTransport.BEARER, false);
    new TransactionTemplate(manager).executeWithoutResult(status -> {
      var cached = em.find(AuthSession.class, fixture.id);
      assertThat(cached.isBearer()).isTrue();
      independent().executeWithoutResult(
        inner -> jdbc.update("UPDATE auth_sessions SET transport_kind = 'BROWSER_COOKIE' WHERE id = ?", fixture.id));
      assertThat(em.find(AuthSession.class, fixture.id) == cached && cached.isBearer()).isTrue();
      assertThat(resolve(fixture, SessionTransport.BEARER).isEmpty()).isTrue();
      assertThat(resolve(fixture, SessionTransport.BROWSER_COOKIE).isPresent()).isTrue();
    });
  }

  @Test
  void oldRepeatableReadSnapshotIsSuspendedForFreshLookupAndThenResumed() {
    var fixture = seed(SessionTransport.BEARER, false);
    var outer = new TransactionTemplate(manager);
    outer.setReadOnly(true);
    outer.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    outer.executeWithoutResult(status -> {
      assertThat(count("auth_sessions")).isEqualTo(1);
      independent().executeWithoutResult(inner -> jdbc.update("DELETE FROM auth_sessions WHERE id = ?", fixture.id));
      assertThat(count("auth_sessions")).isEqualTo(1);
      assertThat(resolve(fixture, SessionTransport.BEARER).isEmpty()).isTrue();
      assertThat(count("auth_sessions")).isEqualTo(1);
    });
    assertThat(count("auth_sessions")).isZero();
  }

  @Test
  void snapshotsExposeNoJavaSerializationOrDefaultJsonFields() throws Exception {
    var value = resolve(seed(SessionTransport.BEARER, false), SessionTransport.BEARER).orElseThrow();
    boolean javaRefused = false;
    try (var out = new ObjectOutputStream(new ByteArrayOutputStream())) {
      out.writeObject(value);
    } catch (NotSerializableException expected) {
      javaRefused = true;
    }
    assertThat(javaRefused).isTrue();
    boolean jsonSafe;
    try {
      jsonSafe = "{}".equals(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(value));
    } catch (com.fasterxml.jackson.core.JsonProcessingException expected) {
      jsonSafe = true;
    }
    assertThat(jsonSafe).isTrue();
    try {
      jsonSafe = "{}".equals(tools.jackson.databind.json.JsonMapper.builder().build().writeValueAsString(value));
    } catch (tools.jackson.databind.exc.InvalidDefinitionException expected) {
      jsonSafe = true;
    }
    assertThat(jsonSafe).isTrue();
    assertThat(AuthenticatedSession.class.getConstructors().length).isZero();
  }

  @Test
  void existingHttpRemainsBearerOnlyAndDoesNotRegisterBrowserRoutesOrCookies() throws Exception {
    var bearer = seed(SessionTransport.BEARER, false);
    var reserved = seed(SessionTransport.BROWSER_COOKIE, false);
    var ok = http.perform(post(ApiPaths.AUTH_ME).header("Authorization", "Bearer " + bearer.raw)).andReturn()
      .getResponse();
    assertThat(ok.getStatus()).isEqualTo(200);
    assertThat(ok.getHeaders("Set-Cookie").isEmpty()).isTrue();
    for (var request : List.of(post(ApiPaths.AUTH_ME).header("Authorization", "Bearer " + reserved.raw),
      post(ApiPaths.AUTH_ME).header("Cookie", BrowserCredentialParser.SESSION_COOKIE + "=" + reserved.raw),
      get("/api/v1/browser/session").header("Cookie", BrowserCredentialParser.SESSION_COOKIE + "=" + reserved.raw))) {
      var denied = http.perform(request).andReturn().getResponse();
      assertThat(denied.getStatus()).isEqualTo(401);
      assertThat(denied.getHeaders("Set-Cookie").isEmpty()).isTrue();
    }
  }

  @Test
  void directBindingKeepsDigestsAndOwnerMetadataOutOfJdbcTrace(CapturedOutput output) {
    var fixture = seed(SessionTransport.BEARER, false);
    var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("org.springframework.jdbc");
    var previous = logger.getLevel();
    logger.setLevel(ch.qos.logback.classic.Level.TRACE);
    try {
      assertThat(resolve(fixture, SessionTransport.BEARER).isPresent()).isTrue();
      assertThat(!output.getAll().contains(fixture.raw) && !output.getAll().contains(fixture.digest)
        && !output.getAll().contains(fixture.owner.toString())).isTrue();
    } finally {
      logger.setLevel(previous);
    }
  }

  @Test
  void expiryDuringTransactionCompletionRefusesTheSnapshot() {
    var fixture = seed(SessionTransport.BEARER, false);
    var completing = new PlatformTransactionManager() {
      public TransactionStatus getTransaction(TransactionDefinition definition) {
        return manager.getTransaction(definition);
      }
      public void rollback(TransactionStatus status) {
        manager.rollback(status);
      }
      public void commit(TransactionStatus status) {
        manager.commit(status);
        clock.advance(60);
      }
    };
    assertThat(new AuthenticatedSessionResolver(source, completing, clock)
      .resolve(fixture.digest, SessionTransport.BEARER).isEmpty()).isTrue();
  }

  private java.util.Optional<AuthenticatedSession> resolve(Fixture fixture, SessionTransport transport) {
    var candidate = transport == SessionTransport.BEARER
      ? BrowserCredentialParser.parse(List.of("Bearer " + fixture.raw), List.of())
      : BrowserCredentialParser.parse(List.of(), List.of(BrowserCredentialParser.SESSION_COOKIE + "=" + fixture.raw));
    return BrowserSessionResolver.resolve(candidate.orElseThrow(), resolver);
  }

  private Fixture seed(SessionTransport transport, boolean verified) {
    UUID owner = UUID.randomUUID(), id = UUID.randomUUID();
    String raw = token(), digest = SessionTokenDigest.digest(raw);
    var now = OffsetDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    var expiry = clock.instant().plusSeconds(60);
    jdbc.update(
      "INSERT INTO users (id,email,password_hash,created_at,legacy_access_granted,email_verified_at,delivery_email) VALUES (?,?,?,?,?,?,?)",
      owner, "session-" + owner + "@example.invalid", "synthetic-unused-hash", now, !verified, verified ? now : null,
      verified ? "session-" + owner + "@example.invalid" : null);
    jdbc.update(
      "INSERT INTO auth_sessions (id,user_id,token_digest,created_at,expires_at,transport_kind) VALUES (?,?,?,?,?,?)",
      id, owner, digest, now, OffsetDateTime.ofInstant(expiry, ZoneOffset.UTC), transport.name());
    return new Fixture(owner, id, raw, digest, expiry);
  }

  private int count(String table) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
  }
  private TransactionTemplate independent() {
    var tx = new TransactionTemplate(manager);
    tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    return tx;
  }
  static String token() {
    byte[] bytes = new byte[32];
    new SecureRandom().nextBytes(bytes);
    try {
      return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    } finally {
      Arrays.fill(bytes, (byte) 0);
    }
  }
  private record Fixture(UUID owner, UUID id, String raw, String digest, Instant expiry) {
    @Override
    public String toString() {
      return "ResolverFixture[redacted]";
    }
  }
  static class MutableClock extends Clock {
    private Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
    void advance(long seconds) {
      now = now.plusSeconds(seconds);
    }
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }
    public Clock withZone(ZoneId zone) {
      return this;
    }
    public Instant instant() {
      return now;
    }
  }
}
