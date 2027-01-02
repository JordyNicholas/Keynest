package dev.keynest.manager.agentrun;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import dev.keynest.manager.agent.AgentAnswers;
import dev.keynest.manager.agent.AgentConnections;
import dev.keynest.manager.agentrun.AgentRunFailure.Code;
import dev.keynest.manager.auth.AuthenticatedSession;
import dev.keynest.manager.auth.OwnerSessionProof;
import dev.keynest.manager.auth.SessionTransport;
import dev.keynest.manager.auth.secondfactor.SecondFactorFailure;
import dev.keynest.manager.auth.secondfactor.SecondFactorService;
import dev.keynest.manager.helper.AskPermissions;
import dev.keynest.manager.helper.HelperTasks;
import dev.keynest.manager.helper.Helpers;
import dev.keynest.manager.keyring.VaultKeys;
import dev.keynest.manager.vault.VaultRunItems;
import java.util.Map;
import java.util.UUID;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** ADR-0047 §4 and §5: refusals that depend on the installation or the session rather than on the step. */
class AgentRunStepsTest {
  private final AgentAnswers answers = mock(AgentAnswers.class);
  private final VaultKeys keys = mock(VaultKeys.class);
  private final OwnerSessionProof proof = mock(OwnerSessionProof.class);
  private final SecondFactorService secondFactors = mock(SecondFactorService.class);
  private final Helpers helpers = mock(Helpers.class);
  private final AgentRunSteps setup = new AgentRunSteps(helpers, mock(HelperTasks.class), mock(AgentRuns.class),
    mock(AskPermissions.class), mock(AgentConnections.class), answers, mock(VaultRunItems.class), keys, proof,
    secondFactors);
  private final AuthenticatedSession session = mock(AuthenticatedSession.class);
  private final AgentRunSteps.StartHelper step = new AgentRunSteps.StartHelper(null, "Office PC");

  @Test
  void nothingIsSetUpUnderThePublicDemoKeyBeforeTheKeyringWritesDataKeysOrWithoutABrowserSession() {
    when(session.transport()).thenReturn(SessionTransport.BEARER);
    refused(Code.AGENT_RUN_BROWSER_SESSION_REQUIRED);
    when(session.transport()).thenReturn(SessionTransport.BROWSER_COOKIE);
    when(keys.writesUnderDemoKey()).thenReturn(true);
    refused(Code.AGENT_RUN_DEMO_KEY);
    when(keys.keyringEnabled()).thenReturn(true);
    refused(Code.AGENT_RUN_CUSTODY_NOT_READY);
    refuses(Code.AGENT_RUN_BROWSER_SESSION_REQUIRED, () -> setup.options(null, step));
    verifyNoInteractions(answers, proof, secondFactors, helpers);
  }

  @Test
  void aSessionThatEndedOrCannotBeReadTakesNoStep() {
    when(session.transport()).thenReturn(SessionTransport.BROWSER_COOKIE);
    when(proof.readCurrentHash(session)).thenThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED))
      .thenThrow(new ResponseStatusException(HttpStatus.UNAUTHORIZED))
      .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE))
      .thenThrow(new DataAccessResourceFailureException("canary"));
    refused(Code.AGENT_RUN_SESSION_ENDED);
    refused(Code.AGENT_RUN_FAILED);
    verifyNoInteractions(answers, secondFactors);
  }

  /** An answer that was never judged is taken back. When even that fails, it stays counted, the safe side. */
  @Test
  void anAnswerThatWasNotJudgedIsNotCountedAsWrong() {
    UUID owner = UUID.randomUUID();
    when(session.transport()).thenReturn(SessionTransport.BROWSER_COOKIE);
    when(session.ownerId()).thenReturn(owner);
    when(session.digest()).thenReturn("digest");
    when(proof.readCurrentHash(session)).thenReturn("hash");
    when(answers.reserve(owner)).thenReturn(true);
    when(secondFactors.confirmExactly(any(), any(), any(), any(), any(), any(), any()))
      .thenThrow(new SecondFactorFailure(SecondFactorFailure.Code.SECOND_FACTOR_FAILED));
    refuses(Code.AGENT_RUN_FAILED, () -> setup.confirm(session, step, "{}"));
    verify(answers).release(owner);
    doThrow(new DataAccessResourceFailureException("canary")).when(answers).release(owner);
    refuses(Code.AGENT_RUN_FAILED, () -> setup.confirm(session, step, "{}"));
    // Without the count nothing is judged at all.
    when(answers.reserve(owner)).thenThrow(new DataAccessResourceFailureException("canary"));
    refuses(Code.AGENT_RUN_FAILED, () -> setup.confirm(session, step, "{}"));
    verify(secondFactors, org.mockito.Mockito.times(2)).confirmExactly(any(), any(), any(), any(), any(), any(), any());
  }

  @Test
  void aStepNeverPrintsWhatItIsFor() {
    assertThat(step).hasToString("StartHelper[redacted]");
    assertThat(new AgentRunSteps.AllowTask(UUID.randomUUID(), 1, Map.of("TOKEN", UUID.randomUUID())))
      .hasToString("AllowTask[redacted]");
  }

  private void refused(Code code) {
    refuses(code, () -> setup.options(session, step));
    refuses(code, () -> setup.confirm(session, step, "{}"));
  }

  private static void refuses(Code code, ThrowingCallable call) {
    assertThatThrownBy(call)
      .isInstanceOfSatisfying(AgentRunFailure.class, failure -> assertThat(failure.code()).isEqualTo(code))
      .hasNoCause();
  }
}
