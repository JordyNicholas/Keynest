package dev.keynest.manager.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.keynest.manager.testing.TestAccounts;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/** #413: browser logout revokes only browser cookie sessions; a bearer session is never accepted or deleted. */
@SpringBootTest
class BrowserLogoutGuardTest {
  @Autowired
  AuthService auth;
  @Autowired
  TestAccounts accounts;
  @Autowired
  AuthenticatedSessionResolver sessions;

  @Test
  void refusesBearerAuthorityAndLeavesItLive() {
    var owner = accounts.register(UUID.randomUUID() + "@example.invalid", "Synthetic guard passphrase!42");
    String digest = SessionTokenDigest.digest(owner.token());
    var bearer = sessions.resolve(digest, SessionTransport.BEARER).orElseThrow();
    assertThatThrownBy(() -> auth.logoutBrowser(bearer)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> auth.logoutBrowser(null)).isInstanceOf(IllegalArgumentException.class);
    var relabelled = new AuthenticatedSession(owner.userId(), digest, bearer.expiresAt(),
      SessionTransport.BROWSER_COOKIE);
    auth.logoutBrowser(relabelled);
    assertThat(sessions.resolve(digest, SessionTransport.BEARER)).as("bearer row is not a browser row").isPresent();
  }
}
