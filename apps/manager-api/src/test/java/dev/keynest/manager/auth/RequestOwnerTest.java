package dev.keynest.manager.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

/** #413 slice 7: a browser session snapshot travels only with matching browser-cookie provenance. */
class RequestOwnerTest {
  private static UserAccount owner(UUID id) {
    var account = mock(UserAccount.class);
    when(account.getId()).thenReturn(id);
    return account;
  }

  @Test
  void browserSessionIsExposedOnlyForAMatchingBrowserCookieOwner() {
    UUID id = UUID.randomUUID();
    var session = new AuthenticatedSession(id, "c".repeat(64), Instant.now().plusSeconds(60),
      SessionTransport.BROWSER_COOKIE);
    var request = new MockHttpServletRequest();
    RequestOwner.set(request, owner(id), SessionTransport.BROWSER_COOKIE, session);
    assertThat(RequestOwner.browserSession(request)).isSameAs(session);
    assertThat(RequestOwner.optional(request)).isNotNull();

    RequestOwner.set(request, owner(id), SessionTransport.BEARER);
    assertThat(RequestOwner.browserSession(request)).as("bearer replaces the snapshot").isNull();
    RequestOwner.clear(request);
    assertThat(RequestOwner.browserSession(request)).isNull();
    assertThat(RequestOwner.optional(request)).isNull();

    // Mismatches are programming errors, refused before anything is set.
    assertThatThrownBy(() -> RequestOwner.set(request, owner(id), SessionTransport.BROWSER_COOKIE, null))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> RequestOwner.set(request, owner(id), SessionTransport.BEARER, session))
      .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
      () -> RequestOwner.set(request, owner(UUID.randomUUID()), SessionTransport.BROWSER_COOKIE, session))
      .isInstanceOf(IllegalArgumentException.class);
    var bearerSnapshot = new AuthenticatedSession(id, "d".repeat(64), Instant.now().plusSeconds(60),
      SessionTransport.BEARER);
    assertThatThrownBy(() -> RequestOwner.set(request, owner(id), SessionTransport.BROWSER_COOKIE, bearerSnapshot))
      .isInstanceOf(IllegalArgumentException.class);
    assertThat(RequestOwner.transport(request)).isNull();
    // A forged attribute without the transport marker is never a browser session.
    request.setAttribute(RequestOwner.SESSION, session);
    assertThat(RequestOwner.browserSession(request)).isNull();
  }
}
