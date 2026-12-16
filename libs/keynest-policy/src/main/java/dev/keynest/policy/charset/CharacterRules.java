package dev.keynest.policy.charset;

import java.util.List;
import java.util.Objects;

/**
 * Character rules of a version 2 policy: every character comes from {@code allowed}, and the password holds at least
 * one character from each {@code required} group.
 *
 * @param allowed  characters a password may use
 * @param required groups; each needs at least one character of the password
 */
public record CharacterRules(CharacterSet allowed, List<CharacterSet> required) {

  /** Most required groups in one policy. */
  public static final int MAX_REQUIRED_GROUPS = 8;

  public CharacterRules {
    Objects.requireNonNull(allowed, "allowed");
    required = required == null ? List.of() : List.copyOf(required);
    if (required.size() > MAX_REQUIRED_GROUPS) {
      throw new IllegalArgumentException("at most " + MAX_REQUIRED_GROUPS + " required character groups");
    }
  }
}
