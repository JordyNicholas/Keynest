package dev.keynest.manager.vault;

/**
 * A vault write committed, but the rollback anchor could not record its commit (ADR-0025 §2, step 3). The API reports
 * the write as uncertain: the client checks the vault before trying again. The process keeps the new state and accepts
 * only it, and the next successful append for that user records it. The message is fixed.
 */
public final class VaultWriteUncertain extends RuntimeException {

  static final String MESSAGE = "vault write uncertain: it committed but the rollback anchor could not record it";

  VaultWriteUncertain() {
    super(MESSAGE);
  }
}
