package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.auth.AuthenticatedSession;
import dev.keynest.manager.auth.OwnerSessionProof;
import dev.keynest.manager.security.PasswordHashingService;
import dev.keynest.manager.auth.RequestOwner;
import dev.keynest.manager.auth.SessionTransport;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.vault.RestorePlansFixture;
import dev.keynest.manager.vault.VaultRestoreService;
import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/**
 * #413 slice 7 review: a session-store failure on the browser restore path is the fixed {@code 503 RESTORE_FAILED},
 * never an unmapped 500, and nothing is restored or consumed.
 */
class VaultRestoreBrowserFailureTest {
  private final UUID owner = UUID.randomUUID();
  private final OwnerSessionProof proof = mock(OwnerSessionProof.class);
  private final VaultRestoreService restore = mock(VaultRestoreService.class);
  private final RestorePlansFixture plans = RestorePlansFixture.h2();
  private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new VaultRestoreController(mock(AuthService.class),
    mock(PasswordHashingService.class), restore, plans.plans(), proof)).build();

  private MockHttpServletRequestBuilder browser(MockHttpServletRequestBuilder request) {
    var account = mock(UserAccount.class);
    when(account.getId()).thenReturn(owner);
    var session = mock(AuthenticatedSession.class);
    when(session.ownerId()).thenReturn(owner);
    when(session.transport()).thenReturn(SessionTransport.BROWSER_COOKIE);
    when(session.digest()).thenReturn("e".repeat(64));
    return request.with(servlet -> {
      RequestOwner.set(servlet, account, SessionTransport.BROWSER_COOKIE, session);
      return servlet;
    }).contentType(MediaType.APPLICATION_JSON);
  }

  private static String file() {
    return Base64.getEncoder().encodeToString("synthetic encrypted backup".getBytes());
  }

  @Test
  void storeFailureWhilePreviewingIsAFixed503() throws Exception {
    when(proof.readCurrentHash(any())).thenThrow(new IllegalStateException("synthetic SQL detail"));
    var response = mvc
      .perform(browser(post(ApiPaths.VAULT_RESTORE_PREVIEW))
        .content("{\"file\":\"" + file() + "\",\"backupPassphrase\":\"Synthetic backup phrase\"}"))
      .andReturn().getResponse();
    assertThat(response.getStatus()).isEqualTo(503);
    assertThat(response.getContentAsString()).isEqualTo("{\"code\":\"RESTORE_FAILED\"}");
    assertThat(response.getHeader("Cache-Control")).contains("no-store");
  }

  @Test
  void storeFailureWhileProvingThePasswordIsAFixed503AndRestoresNothing() throws Exception {
    when(proof.verify(any(), any(), any())).thenThrow(new IllegalStateException("synthetic timeout detail"));
    var response = mvc.perform(browser(post(ApiPaths.VAULT_RESTORE_APPLY)).content("{\"file\":\"" + file()
      + "\",\"backupPassphrase\":\"Synthetic backup phrase\",\"accountPassword\":\"Synthetic account password\","
      + "\"planId\":\"" + "A".repeat(43) + "\"}")).andReturn().getResponse();
    assertThat(response.getStatus()).isEqualTo(503);
    assertThat(response.getContentAsString()).isEqualTo("{\"code\":\"RESTORE_FAILED\"}");
    verify(restore, never()).restore(any(), any(), any(), any(), any(), any());
  }

  /** ADR-0033 §2: too many wrong passwords stay 429 with Retry-After, not a failed restore. */
  @Test
  void tooManyWrongPasswordsAreARateLimitAndRestoreNothing() throws Exception {
    var headers = new org.springframework.http.HttpHeaders();
    headers.set("Retry-After", "30");
    when(proof.verify(any(), any(), any())).thenThrow(new org.springframework.web.server.ResponseStatusException(
      org.springframework.http.HttpStatus.TOO_MANY_REQUESTS, "synthetic detail") {
      @Override
      public org.springframework.http.HttpHeaders getHeaders() {
        return headers;
      }
    });
    var response = mvc.perform(browser(post(ApiPaths.VAULT_RESTORE_APPLY)).content("{\"file\":\"" + file()
      + "\",\"backupPassphrase\":\"Synthetic backup phrase\",\"accountPassword\":\"Synthetic account password\","
      + "\"planId\":\"" + "A".repeat(43) + "\"}")).andReturn().getResponse();
    assertThat(response.getStatus()).isEqualTo(429);
    assertThat(response.getHeader("Retry-After")).isEqualTo("30");
    assertThat(response.getContentAsString()).isEqualTo("{\"code\":\"RATE_LIMITED\"}");
    verify(restore, never()).restore(any(), any(), any(), any(), any(), any());
  }

  /**
   * #436 review follow-up: the controller's transaction guard refuses a session revoked after password proof with 401;
   * the service runs this guard inside its transaction (bearer placement: VaultRestoreAuthorizationIntegrationTest).
   */
  @Test
  void transactionGuardRefusesASessionRevokedAfterPasswordProof() throws Exception {
    when(proof.readCurrentHash(any())).thenReturn("synthetic-current-hash");
    when(proof.verify(any(), any(), any())).thenReturn("synthetic-current-hash");
    when(proof.current(any(), any())).thenReturn(false);
    when(restore.preview(any(), any(), any(), any())).thenReturn(
      new VaultRestoreService.Preview(1, "a".repeat(64) + "." + "b".repeat(64), java.time.Instant.now(), true));
    var guardRan = new java.util.concurrent.atomic.AtomicBoolean();
    when(restore.restore(any(), any(), any(), any(), any(), any())).thenAnswer(invocation -> {
      guardRan.set(true);
      invocation.<Runnable>getArgument(5).run();
      throw new AssertionError("writes after a refused guard");
    });
    String preview = mvc
      .perform(browser(post(ApiPaths.VAULT_RESTORE_PREVIEW))
        .content("{\"file\":\"" + file() + "\",\"backupPassphrase\":\"Synthetic backup phrase\"}"))
      .andReturn().getResponse().getContentAsString();
    String plan = new com.fasterxml.jackson.databind.ObjectMapper().readTree(preview).path("planId").asText();
    var response = mvc.perform(browser(post(ApiPaths.VAULT_RESTORE_APPLY)).content("{\"file\":\"" + file()
      + "\",\"backupPassphrase\":\"Synthetic backup phrase\",\"accountPassword\":\"Synthetic account password\","
      + "\"planId\":\"" + plan + "\"}")).andReturn().getResponse();
    assertThat(guardRan).isTrue();
    assertThat(response.getStatus()).isEqualTo(401);
    assertThat(response.getContentAsString()).isEqualTo("{\"code\":\"RESTORE_SESSION_REQUIRED\"}");
  }

  @AfterEach
  void closePlans() {
    plans.close();
  }
}
