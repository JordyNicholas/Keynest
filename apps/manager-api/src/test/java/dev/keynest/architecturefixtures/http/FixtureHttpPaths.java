package dev.keynest.architecturefixtures.http;

/**
 * Test-only HTTP primitive (like route constants); depends on nothing. A method, not a constant, because the
 * compiler inlines {@code static final String} constants and the dependency would vanish from the bytecode.
 */
public final class FixtureHttpPaths {
  public static String route() {
    return "/fixture";
  }

  private FixtureHttpPaths() {
  }
}
