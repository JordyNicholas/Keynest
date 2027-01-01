package dev.keynest.manager.ai;

import dev.keynest.manager.auth.AiKeyConfirmations;
import dev.keynest.manager.auth.AuthenticatedSession;
import dev.keynest.manager.auth.OwnerSessionProof;
import dev.keynest.manager.auth.SessionTransport;
import dev.keynest.manager.auth.UserAccount;
import dev.keynest.manager.auth.UserAccountRepository;
import dev.keynest.manager.config.AiProperties;
import dev.keynest.manager.keyring.VaultKeys;
import dev.keynest.manager.security.SecurityEventLogger;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionSystemException;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** ADR-0041 §3 and §4: what refuses a save or a use before a provider or the stored key is touched. */
class SavedAiKeysTest {
  private static final String KEY = "synthetic-key-never-sent";
  private final UUID owner = UUID.randomUUID();
  private final AuthenticatedSession browser = session(SessionTransport.BROWSER_COOKIE);
  private final AiProperties properties = new AiProperties();
  private final AiAdmission admission = mock(AiAdmission.class);
  private final AiProvider provider = mock(AiProvider.class);
  private final SavedAiKeyStore store = mock(SavedAiKeyStore.class);
  private final SavedAiKeySecrets secrets = mock(SavedAiKeySecrets.class);
  private final VaultKeys keys = mock(VaultKeys.class);
  private final AiKeyConfirmations confirmations = mock(AiKeyConfirmations.class);
  private final OwnerSessionProof proof = mock(OwnerSessionProof.class);
  private final UserAccountRepository users = mock(UserAccountRepository.class);
  private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
  private SavedAiKeys saved;

  @BeforeEach
  void readyToSave() {
    properties.setEnabled(true);
    properties.setSavedKeysEnabled(true);
    when(provider.id()).thenReturn("gemini");
    when(provider.configured()).thenReturn(true);
    when(provider.needsKey()).thenReturn(true);
    when(proof.readCurrentHash(any())).thenReturn("synthetic-hash");
    when(store.secondFactor(owner)).thenReturn(Optional.of(OffsetDateTime.now()));
    when(confirmations.maySave(browser)).thenReturn(true);
    saved = new SavedAiKeys(properties, List.of(provider), admission, store, secrets, keys, confirmations, proof, users,
      mock(EntityManager.class), Clock.systemUTC(), transactions, Duration.ofDays(90));
  }

  @Test
  void theSwitchStopsSavingAndUsingButNotListingAndCleaning() {
    properties.setSavedKeysEnabled(false);
    refusesToSave(browser, "AI_SAVED_KEYS_DISABLED");
    assertThatThrownBy(() -> saved.open(browser, "gemini")).hasMessage("AI_SAVED_KEYS_DISABLED");
    properties.setSavedKeysEnabled(true);
    properties.setEnabled(false);
    refusesToSave(browser, "AI_SAVED_KEYS_DISABLED");
    assertThat(saved.list(owner)).isEmpty();
    assertThat(saved.removeUnusable()).isZero();
    verify(store).deleteUnusedSince(any());
    verify(store).deleteWithoutTheirSecondFactor();
  }

  @Test
  void onlyABrowserSessionSavesOrUsesAKey() {
    for (var session : new AuthenticatedSession[]{null, session(SessionTransport.BEARER)}) {
      refusesToSave(session, "AI_KEY_SESSION_REQUIRED");
      assertThatThrownBy(() -> saved.open(session, "gemini")).hasMessage("AI_KEY_SESSION_REQUIRED");
    }
  }

  /** ADR-0042 §4: a server that needs no key is never sent one, so there is nothing to save for it. */
  @Test
  void savesNoKeyForAServerThatNeedsNone() {
    when(provider.needsKey()).thenReturn(false);
    refusesToSave(browser, "AI_PROVIDER_UNSUPPORTED");
  }

  @Test
  void savingWaitsUntilTheKeyringMayWriteDataKeys() {
    when(keys.keyringEnabled()).thenReturn(true);
    when(keys.dataKeyWrites()).thenReturn(false);
    refusesToSave(browser, "AI_KEY_CUSTODY_NOT_READY");
  }

  @Test
  void savingIsRefusedUnderThePublicDemoKeyWithoutTwoStepSignInAndWithoutAFreshProof() {
    when(keys.writesUnderDemoKey()).thenReturn(true);
    refusesToSave(browser, "AI_KEY_DEMO_KEY");
    when(confirmations.maySave(browser)).thenReturn(false);
    refusesToSave(browser, "AI_KEY_PROOF_REQUIRED");
    when(store.secondFactor(owner)).thenReturn(Optional.empty());
    refusesToSave(browser, "AI_KEY_SECOND_FACTOR_OFF");
  }

  @Test
  void aUseNeedsASavedKeyAndAConfirmationWithUsesLeft() {
    when(store.usable(owner, "gemini")).thenReturn(Optional.empty());
    assertThatThrownBy(() -> saved.open(browser, "gemini")).hasMessage("AI_SAVED_KEY_MISSING");
    when(store.usable(owner, "gemini")).thenReturn(Optional.of(row()));
    when(confirmations.find(browser)).thenReturn(Optional.empty());
    assertThatThrownBy(() -> saved.open(browser, "gemini")).hasMessage("AI_KEY_CONFIRMATION_REQUIRED");
    verify(secrets, never()).open(any());
  }

  /** The AI request limits hold for the check of a new key and for a saved key: nothing is sent and no use is counted. */
  @Test
  void spentLimitsStopACheckAndAUseBeforeTheProviderAndTheKey() {
    when(admission.acquire(owner)).thenThrow(new AiFailure(AiFailure.Code.AI_RATE_LIMITED));
    when(admission.acquire(owner, false)).thenThrow(new AiFailure(AiFailure.Code.AI_RATE_LIMITED));
    refusesToSave(browser, "AI_RATE_LIMITED");
    when(store.usable(owner, "gemini")).thenReturn(Optional.of(row()));
    when(confirmations.find(browser))
      .thenReturn(Optional.of(new AiKeyConfirmations.Confirmation(Instant.now().plusSeconds(60), 1, null)));
    var calls = new AiProviderCalls(admission, saved, mock(SecurityEventLogger.class));
    assertThatThrownBy(() -> calls.call(owner, provider, new AiKeySource(null, true, browser), credential -> {
      throw new AssertionError("no call");
    })).hasMessage("AI_RATE_LIMITED");
    verify(confirmations, never()).countUse(any());
    verify(secrets, never()).open(any());
  }

  /** A use whose commit fails never reaches a caller who would clear the key, so opening clears it. */
  @Test
  void aKeyOpenedInATransactionThatDoesNotCommitIsCleared() {
    when(store.usable(owner, "gemini")).thenReturn(Optional.of(row()));
    when(confirmations.find(browser))
      .thenReturn(Optional.of(new AiKeyConfirmations.Confirmation(Instant.now().plusSeconds(60), 1, null)));
    when(proof.current(any(), any())).thenReturn(true);
    when(confirmations.countUse(browser)).thenReturn(true);
    when(users.findForPolicyUpdate(owner)).thenReturn(Optional.of(mock(UserAccount.class)));
    when(secrets.open(any())).thenReturn(KEY.getBytes(StandardCharsets.UTF_8));
    var lost = new TransactionSystemException("synthetic lost commit");
    doThrow(lost).when(transactions).commit(any());
    try (var opening = mockStatic(ProviderCredential.class)) {
      var credential = mock(ProviderCredential.class);
      opening.when(() -> ProviderCredential.opened(any())).thenReturn(credential);
      assertThatThrownBy(() -> saved.open(browser, "gemini")).isSameAs(lost);
      verify(credential).close();
    }
  }

  @Test
  void nothingPrintsAKey() {
    assertThat(row().toString()).isEqualTo("SavedAiKey[redacted]");
    try (var opened = new SavedAiKeys.Opened(new ProviderCredential(KEY), owner, "gemini", UUID.randomUUID())) {
      assertThat(opened.toString()).isEqualTo("OpenedAiKey[redacted]");
    }
  }

  private void refusesToSave(AuthenticatedSession session, String code) {
    assertThatThrownBy(() -> saved.save(session, "gemini", KEY)).hasMessage(code).hasNoCause();
    verify(provider, never()).check(any());
    verify(secrets, never()).seal(any(), any(), anyLong(), anyString(), any());
  }

  private SavedAiKeyStore.Row row() {
    return new SavedAiKeyStore.Row(owner, "gemini", UUID.randomUUID(), new byte[64], 1, Instant.now(), null, null);
  }

  private AuthenticatedSession session(SessionTransport transport) {
    var session = mock(AuthenticatedSession.class);
    when(session.ownerId()).thenReturn(owner);
    when(session.transport()).thenReturn(transport);
    return session;
  }
}
