package dev.keynest.policy.rules;

import dev.keynest.policy.PasswordPolicy;
import dev.keynest.policy.charset.CharacterClass;
import dev.keynest.policy.charset.CharacterSet;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Strict, bounded reader for the Password Rules language (the {@code passwordrules} attribute and Apple's
 * password-manager-resources quirks). It follows the published parser's canonical meaning: required characters are
 * also allowed, nothing allowed means every printable ASCII character, {@code unicode} reads as
 * {@code ascii-printable}, and the highest {@code minlength}, the lowest {@code maxlength} and the lowest
 * {@code max-consecutive} win.
 *
 * <p>Unlike the published parser, which skips what it cannot read, this one refuses the whole string with a
 * {@link PasswordRulesException}. Two leniencies remain, each reported as a note: characters outside printable ASCII
 * inside a custom set are skipped, and so is a {@code -} that is not the first character of a custom set.
 */
public final class PasswordRulesParser {

  /** Longest input accepted. */
  public static final int MAX_INPUT_LENGTH = 2_048;

  /** Largest length value accepted, as in the policy schema. */
  public static final int MAX_LENGTH_VALUE = 1_024;

  private final String input;
  private int position;
  private final List<String> notes = new ArrayList<>();

  private PasswordRulesParser(String input) {
    this.input = input;
  }

  /**
   * Reads a rules string.
   *
   * @throws PasswordRulesException when the string is empty, too long or malformed, or says nothing a policy can use
   */
  public static Parsed parse(String rules) {
    if (rules == null || rules.isBlank()) {
      throw new PasswordRulesException("rules.empty", 0, "the rules are empty");
    }
    if (rules.length() > MAX_INPUT_LENGTH) {
      throw new PasswordRulesException("rules.too_long", MAX_INPUT_LENGTH,
        "the rules are longer than " + MAX_INPUT_LENGTH + " characters");
    }
    return new PasswordRulesParser(rules).parseAll();
  }

  /**
   * Reads a rules string and builds the policy that applies it on top of {@code account}.
   *
   * @see PasswordRules#toPolicy(String, PasswordPolicy)
   */
  public static PasswordRules.Converted parseToPolicy(String rules, String policyId, PasswordPolicy account) {
    return parse(rules).rules().toPolicy(policyId, account);
  }

  private Parsed parseAll() {
    List<CharacterSet> required = new ArrayList<>();
    CharacterSet allowed = null;
    Integer minLength = null;
    Integer maxLength = null;
    Integer maxConsecutive = null;

    skipWhitespace();
    while (position < input.length()) {
      int nameStart = position;
      String name = identifier();
      if (name.isEmpty()) {
        throw error("rules.expected_property", nameStart, "expected a property name");
      }
      if (position >= input.length() || input.charAt(position) != ':') {
        throw error("rules.expected_colon", position, "expected ':' after a property name");
      }
      position++;
      skipWhitespace();
      if (position >= input.length() || input.charAt(position) == ';') {
        throw error("rules.empty_value", position, "a property has no value");
      }
      switch (name) {
        case "required" -> required.add(characterSet());
        case "allowed" -> {
          CharacterSet set = characterSet();
          allowed = allowed == null ? set : allowed.union(set);
        }
        case "minlength" -> {
          int value = integer(1, MAX_LENGTH_VALUE);
          minLength = minLength == null ? value : Math.max(minLength, value);
        }
        case "maxlength" -> {
          int value = integer(1, MAX_LENGTH_VALUE);
          maxLength = maxLength == null ? value : Math.min(maxLength, value);
        }
        case "max-consecutive" -> {
          int value = integer(PasswordPolicy.MIN_MAX_CONSECUTIVE, Integer.MAX_VALUE);
          maxConsecutive = maxConsecutive == null ? value : Math.min(maxConsecutive, value);
        }
        case "max-repeating", "max-sequential" ->
          throw error("rules.unsupported_property", nameStart, "this property is not supported");
        default -> throw error("rules.unknown_property", nameStart, "unknown property");
      }
      skipWhitespace();
      if (position < input.length()) {
        if (input.charAt(position) != ';') {
          throw error("rules.expected_separator", position, "expected ';' between properties");
        }
        position++;
        skipWhitespace();
      }
    }

    if (!required.isEmpty()) {
      // Every required character is allowed; a group that holds all of another group adds nothing, so it goes
      // before the groups are counted.
      for (CharacterSet group : required) {
        allowed = allowed == null ? group : allowed.union(group);
      }
      required = new ArrayList<>(PasswordRulesWriter.withoutImpliedGroups(required));
    }
    if (required.size() > dev.keynest.policy.charset.CharacterRules.MAX_REQUIRED_GROUPS) {
      throw error("rules.too_many_groups", 0,
        "at most " + dev.keynest.policy.charset.CharacterRules.MAX_REQUIRED_GROUPS + " required groups");
    }
    if (minLength != null && maxLength != null && minLength > maxLength) {
      throw error("rules.length_conflict", 0, "minlength is greater than maxlength");
    }
    if (maxConsecutive != null && maxConsecutive > PasswordPolicy.MAX_MAX_CONSECUTIVE) {
      // A limit above the policy's highest value never binds a Keynest password; record it and carry on.
      notes.add(
        "max-consecutive " + maxConsecutive + " is above " + PasswordPolicy.MAX_MAX_CONSECUTIVE + " and was dropped");
      maxConsecutive = null;
    }
    if (allowed == null && required.isEmpty()) {
      allowed = CharacterSet.asciiPrintable();
    } else if (allowed == null) {
      allowed = required.get(0);
    }
    PasswordRules rules = new PasswordRules(allowed, required, minLength, maxLength, maxConsecutive);
    return new Parsed(rules, List.copyOf(notes));
  }

  /** Comma-separated class names and custom sets. */
  private CharacterSet characterSet() {
    List<CharacterClass> classes = new ArrayList<>();
    StringBuilder custom = new StringBuilder();
    while (true) {
      int start = position;
      if (input.charAt(position) == '[') {
        custom.append(customSet());
      } else {
        String name = identifier().toLowerCase(Locale.ROOT);
        switch (name) {
          case "upper", "lower", "digit", "special" -> classes.add(CharacterClass.fromWire(name));
          case "ascii-printable", "unicode" -> classes.addAll(List.of(CharacterClass.values()));
          case "" -> throw error("rules.expected_value", start, "expected a character class");
          default -> throw error("rules.unknown_class", start, "unknown character class");
        }
      }
      skipWhitespace();
      if (position >= input.length() || input.charAt(position) == ';') {
        break;
      }
      if (input.charAt(position) != ',') {
        throw error("rules.expected_separator", position, "expected ',' or ';' after a character class");
      }
      position++;
      skipWhitespace();
      if (position >= input.length() || input.charAt(position) == ';') {
        throw error("rules.expected_value", position, "expected a character class after ','");
      }
    }
    String distinct = custom.chars().distinct()
      .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
    return CharacterSet.of(classes, distinct);
  }

  /**
   * A {@code [...]} set, read as the published parser reads it: {@code -} counts only as the first character, and a
   * literal {@code ]} is written {@code ]]} at the end.
   */
  private String customSet() {
    int start = position;
    position++;
    StringBuilder result = new StringBuilder();
    int first = position;
    boolean closed = false;
    int skippedOutside = 0;
    while (position < input.length()) {
      char c = input.charAt(position);
      if (c < ' ' || c > '~') {
        skippedOutside++;
        position++;
        continue;
      }
      if (c == '-' && position > first) {
        notes.add("skipped a '-' that is not the first character of a custom set at character " + position);
        position++;
        continue;
      }
      position++;
      if (c == ']') {
        if (position < input.length() && input.charAt(position) == ']') {
          result.append(']');
          position++;
        }
        closed = true;
        break;
      }
      result.append(c);
    }
    if (skippedOutside > 0) {
      notes.add("skipped " + skippedOutside + " character" + (skippedOutside == 1 ? "" : "s")
        + " outside printable ASCII in the custom set at character " + start);
    }
    if (!closed) {
      throw error("rules.unclosed_set", start, "a custom set is not closed with ']'");
    }
    if (result.isEmpty()) {
      throw error("rules.empty_set", start, "a custom set is empty");
    }
    return result.toString();
  }

  private int integer(int min, int max) {
    int start = position;
    long value = 0;
    while (position < input.length() && input.charAt(position) >= '0' && input.charAt(position) <= '9') {
      value = value * 10 + (input.charAt(position) - '0');
      if (value > Integer.MAX_VALUE) {
        throw error("rules.bad_number", start, "the number is too large");
      }
      position++;
    }
    if (position == start) {
      throw error("rules.bad_number", start, "expected a number");
    }
    if (value < min || value > max) {
      throw error("rules.bad_number", start, "the number must be between " + min + " and " + max);
    }
    return (int) value;
  }

  private String identifier() {
    int start = position;
    while (position < input.length()) {
      char c = input.charAt(position);
      if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '-') {
        position++;
      } else {
        break;
      }
    }
    return input.substring(start, position);
  }

  private void skipWhitespace() {
    while (position < input.length()) {
      char c = input.charAt(position);
      if (c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f') {
        position++;
      } else {
        break;
      }
    }
  }

  private static PasswordRulesException error(String code, int at, String message) {
    return new PasswordRulesException(code, at, message);
  }

  /**
   * A parsed rules string.
   *
   * @param rules the canonical rules
   * @param notes what was skipped or dropped while reading, in reading order
   */
  public record Parsed(PasswordRules rules, List<String> notes) {

    public Parsed {
      java.util.Objects.requireNonNull(rules, "rules");
      notes = List.copyOf(notes);
    }
  }
}
