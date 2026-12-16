package dev.keynest.policy.rules;

import dev.keynest.policy.PasswordPolicy;
import dev.keynest.policy.PasswordValidator;
import dev.keynest.policy.charset.CharacterClass;
import dev.keynest.policy.charset.CharacterRules;
import dev.keynest.policy.charset.CharacterSet;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Writes Password Rules strings (ADR-0030 §2). Reading the output with {@link PasswordRulesParser} gives back the same
 * {@link PasswordRules}. When writing a policy, every rule the language cannot carry is listed; nothing is dropped
 * silently.
 */
public final class PasswordRulesWriter {

  /** The version 1 regex that the language carries as {@code max-consecutive: 3}. */
  public static final String REPEAT_REGEX = "(.)\\1{3,}";

  private PasswordRulesWriter() {
  }

  /** The rules string for {@code rules}, in canonical order: required groups, allowed, max-consecutive, lengths. */
  public static String write(PasswordRules rules) {
    Objects.requireNonNull(rules, "rules");
    List<String> parts = new ArrayList<>();
    for (CharacterSet group : rules.required()) {
      parts.add("required: " + values(group));
    }
    parts.add("allowed: " + values(rules.allowed()));
    if (rules.maxConsecutive() != null) {
      parts.add("max-consecutive: " + rules.maxConsecutive());
    }
    if (rules.minLength() != null) {
      parts.add("minlength: " + rules.minLength());
    }
    if (rules.maxLength() != null) {
      parts.add("maxlength: " + rules.maxLength());
    }
    return String.join("; ", parts) + ";";
  }

  /**
   * The rules a policy applies, as far as the language can say them.
   *
   * @return the rules string and the policy fields it cannot carry
   * @throws IllegalArgumentException when the policy needs more required groups than the language allows, as a
   *                                  version 2 policy with all four type rules and eight groups of its own can
   */
  public static Written write(PasswordPolicy policy) {
    Objects.requireNonNull(policy, "policy");
    List<String> notCarried = new ArrayList<>();

    CharacterSet base = policy.characterRules() == null
      ? CharacterSet.asciiPrintable()
      : policy.characterRules().allowed();
    String removed = (policy.excludeAmbiguous() ? PasswordValidator.AMBIGUOUS : "")
      + (policy.forbidWhitespace() ? " " : "");
    CharacterSet allowed = base.without(removed);
    if (allowed == null) {
      throw new IllegalArgumentException("the policy allows no character the language can write");
    }

    // A password must come from the effective allowed set, so each group only ever matches inside it: writing the
    // intersection says the same thing and carries the ambiguous-character and whitespace exclusions.
    List<CharacterSet> groups = new ArrayList<>();
    int typeGroups = 0;
    CharacterSet symbols = CharacterSet.of(List.of(CharacterClass.SPECIAL), "").without(" ");
    Object[][] flags = {{policy.requireUpper(), CharacterSet.of(CharacterClass.UPPER)},
      {policy.requireLower(), CharacterSet.of(CharacterClass.LOWER)},
      {policy.requireDigit(), CharacterSet.of(CharacterClass.DIGIT)}, {policy.requireSymbol(), symbols}};
    for (Object[] flag : flags) {
      if ((Boolean) flag[0]) {
        groups.add(required(allowed, (CharacterSet) flag[1]));
        typeGroups++;
      }
    }
    if (policy.characterRules() != null) {
      for (CharacterSet group : policy.characterRules().required()) {
        groups.add(required(allowed, group));
      }
    }
    groups = withoutImpliedGroups(groups);
    if (groups.size() > CharacterRules.MAX_REQUIRED_GROUPS) {
      throw new IllegalArgumentException("the policy needs more required groups than the language allows");
    }
    if (policy.minCategories() > typeGroups) {
      notCarried.add("minCategories");
    }

    Integer maxConsecutive = policy.maxConsecutive();
    for (String regex : policy.bannedRegexes()) {
      if (REPEAT_REGEX.equals(regex) && (maxConsecutive == null || maxConsecutive > 3)) {
        maxConsecutive = 3;
      } else if (!REPEAT_REGEX.equals(regex)) {
        if (!notCarried.contains("bannedRegexes")) {
          notCarried.add("bannedRegexes");
        }
      }
    }
    if (!policy.bannedSubstrings().isEmpty()) {
      notCarried.add("bannedSubstrings");
    }
    if (policy.forbidUsernameSubstring()) {
      notCarried.add("forbidUsernameSubstring");
    }
    if (policy.maxAgeDays() != null) {
      notCarried.add("maxAgeDays");
    }
    if (policy.characterRules() == null) {
      // A version 1 policy accepts any character on save; the language can only say printable ASCII.
      notCarried.add("allowedCharacters");
    }
    int maxLength = policy.maxLength();
    if (maxLength > PasswordRulesParser.MAX_LENGTH_VALUE) {
      maxLength = PasswordRulesParser.MAX_LENGTH_VALUE;
      notCarried.add("maxLength");
    }
    if (policy.minLength() > maxLength) {
      throw new IllegalArgumentException("the policy's minimum length is longer than the language can write");
    }
    PasswordRules rules = new PasswordRules(allowed, groups, policy.minLength(), maxLength, maxConsecutive);
    return new Written(write(rules), List.copyOf(notCarried));
  }

  /**
   * Removes repeated groups and any group that holds all of another group: a password that meets the smaller group meets
   * the larger one too, so dropping it changes nothing.
   */
  static List<CharacterSet> withoutImpliedGroups(List<CharacterSet> groups) {
    List<CharacterSet> distinct = new ArrayList<>(new java.util.LinkedHashSet<>(groups));
    List<CharacterSet> kept = new ArrayList<>();
    for (CharacterSet group : distinct) {
      boolean implied = false;
      for (CharacterSet other : distinct) {
        if (other != group && !other.equals(group) && other.equals(other.intersect(group))) {
          implied = true;
          break;
        }
      }
      if (!implied) {
        kept.add(group);
      }
    }
    return kept;
  }

  private static CharacterSet required(CharacterSet allowed, CharacterSet group) {
    CharacterSet usable = allowed.intersect(group);
    if (usable == null) {
      throw new IllegalArgumentException("a required group has no allowed character");
    }
    return usable;
  }

  private static String values(CharacterSet set) {
    if (set.classes().size() == CharacterClass.values().length) {
      return "ascii-printable";
    }
    List<String> values = new ArrayList<>();
    for (CharacterClass characterClass : CharacterClass.values()) {
      if (set.classes().contains(characterClass)) {
        values.add(characterClass.wireName());
      }
    }
    String custom = set.customCharacters();
    if (!custom.isEmpty()) {
      values.add(customSet(custom));
    }
    return String.join(", ", values);
  }

  /** A custom set the parser reads back exactly: {@code -} first, {@code ]} written {@code ]]} last. */
  private static String customSet(String characters) {
    StringBuilder body = new StringBuilder("[");
    if (characters.indexOf('-') >= 0) {
      body.append('-');
    }
    characters.chars().filter(c -> c != '-' && c != ']').forEach(c -> body.append((char) c));
    if (characters.indexOf(']') >= 0) {
      body.append("]]");
    } else {
      body.append(']');
    }
    return body.toString();
  }

  /**
   * A policy written as rules.
   *
   * @param rules      the rules string
   * @param notCarried policy fields the language cannot carry, by field name
   */
  public record Written(String rules, List<String> notCarried) {

    public Written {
      Objects.requireNonNull(rules, "rules");
      notCarried = List.copyOf(notCarried);
    }
  }
}
