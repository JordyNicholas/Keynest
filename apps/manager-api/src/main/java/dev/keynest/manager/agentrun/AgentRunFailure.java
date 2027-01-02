package dev.keynest.manager.agentrun;

/** A fixed refusal of a step of agent runs (ADR-0047). The message is the code; nothing else is said. */
public final class AgentRunFailure extends RuntimeException {
  private static final long serialVersionUID = 1L;

  public enum Code {
    AGENT_RUN_INVALID_REQUEST(400), AGENT_RUN_REQUEST_TOO_LARGE(413),
    /** The step needs a browser session. */
    AGENT_RUN_BROWSER_SESSION_REQUIRED(403),
    /** The session ended, or the password changed meanwhile. */
    AGENT_RUN_SESSION_ENDED(401),
    /** The owner has no passkey, or two-step sign-in is off. */
    AGENT_RUN_PASSKEY_NEEDED(409), AGENT_RUN_PASSKEY_INCORRECT(403),
    /** The right passkey, but the device didn't check a fingerprint, a face or a PIN. */
    AGENT_RUN_PERSON_NOT_CHECKED(403),
    /** Five wrong answers: closed until the next browser sign-in. */
    AGENT_RUN_CLOSED(403),
    /** The owner has no such helper, task or agent, or the agent can't be allowed to ask. */
    AGENT_RUN_NOT_FOUND(404), AGENT_RUN_NAME_TAKEN(409), AGENT_RUN_TOO_MANY_HELPERS(409),
    /** The task isn't the one the owner was shown any more. */
    AGENT_RUN_TASK_CHANGED(409),
    /** The run isn't the one the owner was shown: what it would do is known by now, and they weren't shown that. */
    AGENT_RUN_CHANGED(409),
    /** The helper hasn't reported the files of this run yet. */
    AGENT_RUN_STILL_CHECKING(409),
    /** The run was answered, withdrawn or has run out. */
    AGENT_RUN_OVER(409),
    /** The helper runs another command, and would not pick this one up in time. */
    AGENT_RUN_HELPER_BUSY(409),
    /** A task of this name is allowed on another helper. */
    AGENT_RUN_ALLOWED_ELSEWHERE(409),
    /** A chosen item isn't in the Vault, can't be read, or is of a kind a task never gets. */
    AGENT_RUN_LOGIN_REFUSED(409),
    /** The key that would protect it is the public demo key. */
    AGENT_RUN_DEMO_KEY(409),
    /** The keyring is on but this installation doesn't write with per-user data keys yet. */
    AGENT_RUN_CUSTODY_NOT_READY(409), AGENT_RUN_FAILED(503);

    private final int status;

    Code(int status) {
      this.status = status;
    }

    public int status() {
      return status;
    }
  }

  private final Code code;

  public AgentRunFailure(Code code) {
    super(code.name(), null, false, false);
    this.code = code;
  }

  public Code code() {
    return code;
  }
}
