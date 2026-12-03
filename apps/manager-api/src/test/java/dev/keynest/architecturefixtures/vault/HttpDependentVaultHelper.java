package dev.keynest.architecturefixtures.vault;

import dev.keynest.architecturefixtures.http.FixtureHttpPaths;

/** Deliberately invalid test bytecode: a non-controller feature type that uses HTTP primitives. */
public class HttpDependentVaultHelper {
  private final String route = FixtureHttpPaths.route();
}
