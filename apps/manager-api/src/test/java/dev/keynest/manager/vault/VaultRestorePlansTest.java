package dev.keynest.manager.vault;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** Request bindings; storing and using plans is covered by {@link RestorePlansContract}. */
class VaultRestorePlansTest {
  /** #413 slice 7: browser bindings follow the exact session and credential, separated from bearer bindings. */
  @Test
  void browserBindingsAreSessionAndCredentialExactAndRefuseOtherProvenance() {
    UUID owner = UUID.randomUUID();
    String digest = "a".repeat(64);
    var browser = session(owner, digest, dev.keynest.manager.auth.SessionTransport.BROWSER_COOKIE);
    var binding = VaultRestorePlans.browserBinding(browser, "synthetic-hash-1");
    assertThat(binding).isEqualTo(VaultRestorePlans.browserBinding(browser, "synthetic-hash-1"));
    assertThat(binding).isNotEqualTo(VaultRestorePlans.browserBinding(browser, "synthetic-hash-2"));
    assertThat(binding).isNotEqualTo(VaultRestorePlans.browserBinding(
      session(owner, "b".repeat(64), dev.keynest.manager.auth.SessionTransport.BROWSER_COOKIE), "synthetic-hash-1"));
    // A bearer whose raw token equals the digest still gets a different, domain-separated binding.
    var account = org.mockito.Mockito.mock(dev.keynest.manager.auth.UserAccount.class);
    org.mockito.Mockito.when(account.getId()).thenReturn(owner);
    org.mockito.Mockito.when(account.getPasswordHash()).thenReturn("synthetic-hash-1");
    assertThat(binding).isNotEqualTo(VaultRestorePlans.binding("Bearer " + digest, account));
    assertThatThrownBy(() -> VaultRestorePlans
      .browserBinding(session(owner, digest, dev.keynest.manager.auth.SessionTransport.BEARER), "synthetic-hash-1"))
      .isInstanceOf(VaultRestoreFailure.class);
    assertThatThrownBy(() -> VaultRestorePlans.browserBinding(null, "synthetic-hash-1"))
      .isInstanceOf(VaultRestoreFailure.class);
    assertThatThrownBy(() -> VaultRestorePlans.browserBinding(browser, null)).isInstanceOf(VaultRestoreFailure.class);
    assertThat(binding.toString()).doesNotContain(digest, "synthetic-hash-1");
  }

  private static dev.keynest.manager.auth.AuthenticatedSession session(UUID owner, String digest,
    dev.keynest.manager.auth.SessionTransport transport) {
    var session = org.mockito.Mockito.mock(dev.keynest.manager.auth.AuthenticatedSession.class);
    org.mockito.Mockito.when(session.ownerId()).thenReturn(owner);
    org.mockito.Mockito.when(session.digest()).thenReturn(digest);
    org.mockito.Mockito.when(session.transport()).thenReturn(transport);
    return session;
  }

}
