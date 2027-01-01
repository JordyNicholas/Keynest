package dev.keynest.manager.run;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.keynest.manager.auth.AuthenticatedSession;
import dev.keynest.manager.auth.OwnerSessionProof;
import dev.keynest.manager.auth.SessionTransport;
import dev.keynest.manager.auth.UserAccountRepository;
import dev.keynest.manager.auth.secondfactor.SecondFactorService;
import dev.keynest.manager.config.RateLimitProperties;
import dev.keynest.manager.config.RunTokenProperties;
import dev.keynest.manager.keyring.VaultKeys;
import dev.keynest.manager.limits.RateLimitWindows;
import dev.keynest.manager.runtoken.RunTokenDetails;
import dev.keynest.manager.runtoken.RunTokens;
import dev.keynest.manager.vault.VaultRunItems;
import jakarta.persistence.EntityManager;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

/** ADR-0043 §3 and §4: refusals that depend on the installation rather than on the request. */
class RunTokenRefusalsTest {
  private final RunTokenProperties properties = new RunTokenProperties();
  private final RunTokens tokens = mock(RunTokens.class);
  private final VaultRunItems items = mock(VaultRunItems.class);
  private final VaultKeys keys = mock(VaultKeys.class);
  private final OwnerSessionProof proof = mock(OwnerSessionProof.class);
  private final UserAccountRepository users = mock(UserAccountRepository.class);
  private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);

  @Test
  void noTokenIsMadeUnderThePublicDemoKeyOrBeforeTheKeyringWritesDataKeys() {
    properties.setEnabled(true);
    var service = new RunTokenService(properties, tokens, items, keys, proof, mock(SecondFactorService.class), users,
      mock(EntityManager.class), transactions);
    when(keys.writesUnderDemoKey()).thenReturn(true);
    refuses(service, RunTokenFailure.Code.RUN_TOKEN_DEMO_KEY);
    when(keys.keyringEnabled()).thenReturn(true);
    refuses(service, RunTokenFailure.Code.RUN_TOKEN_CUSTODY_NOT_READY);
    verifyNoInteractions(tokens, items, proof);
  }

  private static void refuses(RunTokenService service, RunTokenFailure.Code code) {
    var session = mock(AuthenticatedSession.class);
    when(session.transport()).thenReturn(SessionTransport.BROWSER_COOKIE);
    var details = new RunTokenDetails("Deploy", List.of(new RunTokenDetails.Variable("A", UUID.randomUUID())));
    char[] password = "synthetic".toCharArray();
    assertThatThrownBy(
      () -> service.create(session, password, new SecondFactorService.Proof(null, null, null), details, 30))
      .isInstanceOfSatisfying(RunTokenFailure.class, failure -> assertThat(failure.code()).isEqualTo(code));
    assertThat(password).containsOnly('\0');
  }

  @Test
  void aLimitThatCannotBeCountedGivesNothing() {
    properties.setEnabled(true);
    var windows = mock(RateLimitWindows.class);
    when(tokens.find(any())).thenReturn(Optional.of(UUID.randomUUID()));
    when(windows.hitKey(any(), any())).thenReturn(RateLimitWindows.Outcome.UNAVAILABLE);
    var secrets = new RunSecrets(properties, tokens, items, users, windows, new RateLimitProperties(), transactions);
    assertThatThrownBy(() -> secrets.release(new byte[32])).isInstanceOfSatisfying(RunTokenFailure.class,
      failure -> assertThat(failure.code()).isEqualTo(RunTokenFailure.Code.RUN_UNAVAILABLE));
    verifyNoInteractions(items, transactions);
  }
}
