package dev.keynest.manager.keyring;

import java.util.Objects;

/**
 * A refused data key wrap or unwrap (ADR-0026 part 1). The message is fixed per reason and never carries a key, key
 * ID, user ID or envelope byte.
 */
public final class DataKeyWrapFailure extends RuntimeException {

  private static final long serialVersionUID = 1L;

  /** Why the data key was refused. */
  public enum Reason {
    /** A key ID of the wrong kind on either path: not {@code mk:} for the wrapping key, not {@code dk:} for the data key. */
    WRONG_KEY_KIND("data key refused: wrong key kind"),
    /** The wrapping master key is not in the keyring. */
    UNKNOWN_MASTER_KEY("data key refused: unknown master key"),
    /** The wrapped bytes are not a Seal v2 envelope, or the unwrapped key is not 32 bytes. */
    MALFORMED("data key refused: malformed"),
    /** Wrong master key, another user, a relabelled data key ID or a changed byte. */
    AUTHENTICATION("data key refused: authentication failed"),
    /** The item names a data key that this user does not have. */
    UNKNOWN_DATA_KEY("data key refused: unknown data key"),
    /** The item uses the legacy key, and the keyring holds none. */
    NO_LEGACY_KEY("vault key refused: the keyring has no legacy key"),
    /** The item uses the legacy key, and {@code keynest.keyring.legacy-floor=refuse} refuses it. */
    LEGACY_FLOOR("vault key refused: the legacy key is below keynest.keyring.legacy-floor");

    private final String message;

    Reason(String message) {
      this.message = message;
    }
  }

  private final Reason reason;

  DataKeyWrapFailure(Reason reason) {
    super(Objects.requireNonNull(reason, "reason").message, null, false, false);
    this.reason = reason;
  }

  public Reason reason() {
    return reason;
  }
}
