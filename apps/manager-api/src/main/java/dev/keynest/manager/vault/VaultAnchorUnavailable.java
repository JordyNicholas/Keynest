package dev.keynest.manager.vault;

/**
 * The rollback anchor (ADR-0025) cannot record a vault write, so the write is refused before its commit and nothing
 * changes. The message is fixed and names no item, user or file.
 */
public final class VaultAnchorUnavailable extends RuntimeException {

  static final String MESSAGE = "vault write refused: the rollback anchor cannot record it";

  VaultAnchorUnavailable() {
    super(MESSAGE);
  }

  VaultAnchorUnavailable(Throwable cause) {
    super(MESSAGE, cause);
  }
}
