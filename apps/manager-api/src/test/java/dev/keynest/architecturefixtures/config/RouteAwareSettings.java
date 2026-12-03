package dev.keynest.architecturefixtures.config;

import dev.keynest.architecturefixtures.http.FixtureHttpPaths;

/** Deliberately invalid test bytecode: configuration that depends on another application package. */
public class RouteAwareSettings {
  private final String route = FixtureHttpPaths.route();
}
