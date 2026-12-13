package dev.keynest.manager.vault;

/**
 * The rollback anchor (ADR-0025) cannot record a vault write, so the write is refused before its commit and nothing
 * changes; or it cannot check a read, so the read is refused. The message is fixed and names no item, user or file.
 */
public final class VaultAnchorUnavailable extends RuntimeException {

  static final String MESSAGE = "vault write refused: the rollback anchor cannot record it";

  static final String READ_MESSAGE = "vault read refused: the rollback anchor cannot check it";

  VaultAnchorUnavailable() {
    super(MESSAGE);
  }

  VaultAnchorUnavailable(Throwable cause) {
    super(MESSAGE, cause);
  }

  private VaultAnchorUnavailable(String message, Throwable cause) {
    super(message, cause);
  }

  /** A read check could not run: the writer lock was busy or the row could not be read again. */
  static VaultAnchorUnavailable read(Throwable cause) {
    return new VaultAnchorUnavailable(READ_MESSAGE, cause);
  }
}
