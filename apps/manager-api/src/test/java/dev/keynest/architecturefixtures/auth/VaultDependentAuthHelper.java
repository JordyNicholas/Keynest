package dev.keynest.architecturefixtures.auth;

import dev.keynest.architecturefixtures.vault.FixtureVaultController;

/** Deliberately invalid test bytecode: an auth type that depends on vault. */
public class VaultDependentAuthHelper {
  private FixtureVaultController vault;
}
