package dev.keynest.manager.helper;

import java.util.function.Supplier;

/**
 * A step that waits for the owner's passkey (ADR-0047 §4): either why it can't be taken, or the digest of exactly what
 * the passkey confirms, in hexadecimal, and the step itself, which writes its event in the same transaction. Made afresh
 * under the owner lock for the challenge and again for the answer, so a step whose content changed in between has another
 * digest.
 */
public record Confirmable<T>(Refusal refusal, String content, Supplier<T> step) {
  /** Why a step can't be taken now. */
  public enum Refusal {
    /** A name that isn't allowed, or logins that don't fit the task's variables. */
    INVALID,
    /** Nothing of this owner has that ID, or its row can't be opened. */
    NOT_FOUND,
    /** Another helper of this owner has the name. */
    NAME_TAKEN,
    /** The owner has as many helpers as allowed. */
    TOO_MANY,
    /** The task or the run isn't the one the owner was shown any more. */
    CHANGED,
    /** A task of this name is allowed on another helper. */
    ALLOWED_ELSEWHERE,
    /** The helper hasn't reported the files of this run yet. */
    NOT_YET,
    /** The run was answered already, or it is over. */
    OVER,
    /** The helper is running another command. */
    BUSY
  }

  static <T> Confirmable<T> refused(Refusal refusal) {
    return new Confirmable<>(refusal, null, null);
  }

  @Override
  public String toString() {
    return "Confirmable[" + (refusal == null ? "ready" : refusal) + "]";
  }
}
