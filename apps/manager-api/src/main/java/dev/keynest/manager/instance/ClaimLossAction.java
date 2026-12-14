package dev.keynest.manager.instance;

/**
 * What a process does once its installation claim is lost (ADR-0027 §8). Vault writes and keyring jobs are refused
 * either way. Without a bean of this type the process exits with status 70; tests that must outlive a lost claim declare
 * one.
 */
@FunctionalInterface
public interface ClaimLossAction {
  void lost();
}
