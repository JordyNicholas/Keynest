package dev.keynest.manager.agent;

import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * The count of wrong answers that approving an agent keeps for its owner (ADR-0044 §4), shared with the passkey steps of
 * agent runs (ADR-0047 §4): five in a row close them all, in every session and on every API instance, until the next
 * browser sign-in.
 */
@Service
public class AgentAnswers {
  private final AgentConnectionStore store;

  AgentAnswers(AgentConnectionStore store) {
    this.store = store;
  }

  /** Counts an answer as wrong before it is checked; false when they are closed. */
  public boolean reserve(UUID owner) {
    return store.reserveAnswer(owner, AgentApprovals.WRONG_ANSWERS);
  }

  /** Takes an answer back that wasn't wrong. */
  public void release(UUID owner) {
    store.releaseAnswer(owner);
  }

  /** A right answer, in the transaction that it confirms. */
  public void clear(UUID owner) {
    store.clearAnswers(owner);
  }
}
