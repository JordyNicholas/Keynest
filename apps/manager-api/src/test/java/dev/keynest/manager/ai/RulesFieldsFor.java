package dev.keynest.manager.ai;

import dev.keynest.manager.policy.StatedRules;
import dev.keynest.policy.charset.CharacterSet;
import dev.keynest.policy.rules.PasswordRules;
import dev.keynest.policy.rules.PasswordRulesParser;
import java.util.ArrayList;
import java.util.List;

/**
 * Test-only: the fields a provider would have to answer for Keynest to write {@code rules}. Used by fake providers,
 * and to prove that every expected answer of the success test can be reached through the fields at all. Throws when the
 * rules need something the fields can't say.
 */
public final class RulesFieldsFor {
  private static final String UPPER = "ABCDEFGHIJKLMNOPQRSTUVWXYZ";
  private static final String LOWER = "abcdefghijklmnopqrstuvwxyz";
  private static final String DIGITS = "0123456789";

  private RulesFieldsFor() {
  }

  public static StatedRules rules(String rules) {
    PasswordRules parsed = PasswordRulesParser.parse(rules).rules();
    String allowed = parsed.allowed().characters();
    String allowedSymbols = symbols(allowed);
    StatedRules.Use upper = has(allowed, UPPER) ? StatedRules.Use.ALLOWED : StatedRules.Use.NOT_ALLOWED;
    StatedRules.Use lower = has(allowed, LOWER) ? StatedRules.Use.ALLOWED : StatedRules.Use.NOT_ALLOWED;
    StatedRules.Use digit = has(allowed, DIGITS) ? StatedRules.Use.ALLOWED : StatedRules.Use.NOT_ALLOWED;
    StatedRules.Use symbol = allowedSymbols.isEmpty() ? StatedRules.Use.NOT_ALLOWED : StatedRules.Use.ALLOWED;
    boolean letter = false;
    boolean digitOrSymbol = false;
    String requiredSymbols = null;
    for (CharacterSet group : parsed.required()) {
      String chars = group.characters();
      String groupSymbols = symbols(chars);
      String rest = chars.chars().filter(c -> groupSymbols.indexOf(c) < 0)
        .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
      if (groupSymbols.isEmpty() && rest.equals(UPPER))
        upper = StatedRules.Use.REQUIRED;
      else if (groupSymbols.isEmpty() && rest.equals(LOWER))
        lower = StatedRules.Use.REQUIRED;
      else if (groupSymbols.isEmpty() && rest.equals(DIGITS))
        digit = StatedRules.Use.REQUIRED;
      else if (groupSymbols.isEmpty() && sorted(rest).equals(sorted(UPPER + LOWER)))
        letter = true;
      else if (rest.isEmpty()) {
        symbol = StatedRules.Use.REQUIRED;
        requiredSymbols = narrower(groupSymbols, allowedSymbols);
      } else if (rest.equals(DIGITS)) {
        digitOrSymbol = true;
        requiredSymbols = narrower(groupSymbols, allowedSymbols);
      } else
        throw new IllegalArgumentException("the fields can't say this required group: " + chars);
    }
    String punctuation = allowedSymbols.replace(" ", "");
    boolean space = allowedSymbols.contains(" ");
    boolean any = punctuation.isEmpty() || punctuation.length() == StatedRules.PUNCTUATION.length();
    StatedRules.Spaces spaces = punctuation.isEmpty()
      ? StatedRules.Spaces.NOT_MENTIONED
      : any
        ? (space ? StatedRules.Spaces.NOT_MENTIONED : StatedRules.Spaces.NOT_ALLOWED)
        : (space ? StatedRules.Spaces.ALLOWED : StatedRules.Spaces.NOT_MENTIONED);
    return new StatedRules(true, parsed.minLength(), parsed.maxLength(), upper, lower, digit, symbol, letter,
      digitOrSymbol, any ? StatedRules.Symbols.ANY : StatedRules.Symbols.ONLY_LISTED, any ? null : punctuation,
      requiredSymbols, spaces, parsed.maxConsecutive());
  }

  /** The provider's JSON object for these fields, as the schema names them. */
  static String json(StatedRules fields) {
    var object = new java.util.LinkedHashMap<String, Object>();
    object.put("rules_found", fields.found());
    object.put("min_length", fields.minLength());
    object.put("max_length", fields.maxLength());
    object.put("uppercase", fields.upper().name().toLowerCase(java.util.Locale.ROOT));
    object.put("lowercase", fields.lower().name().toLowerCase(java.util.Locale.ROOT));
    object.put("digit", fields.digit().name().toLowerCase(java.util.Locale.ROOT));
    object.put("symbol", fields.symbol().name().toLowerCase(java.util.Locale.ROOT));
    object.put("letter_of_either_case_required", fields.letterRequired());
    object.put("digit_or_symbol_required", fields.digitOrSymbolRequired());
    object.put("symbols_allowed", fields.symbolsAllowed().name().toLowerCase(java.util.Locale.ROOT));
    object.put("symbols_list", fields.symbolsList());
    object.put("required_symbols_list", fields.requiredSymbolsList());
    object.put("spaces", fields.spaces().name().toLowerCase(java.util.Locale.ROOT));
    object.put("max_consecutive", fields.maxConsecutive());
    try {
      return AiJson.MAPPER.writeValueAsString(object);
    } catch (Exception impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  /** The JSON object for the fields that give {@code rules}. */
  public static String json(String rules) {
    return json(rules(rules));
  }

  /** A provider's answer for a text with no rules. */
  static StatedRules none() {
    return new StatedRules(false, null, null, StatedRules.Use.ALLOWED, StatedRules.Use.ALLOWED, StatedRules.Use.ALLOWED,
      StatedRules.Use.ALLOWED, false, false, StatedRules.Symbols.ANY, null, null, StatedRules.Spaces.NOT_MENTIONED,
      null);
  }

  private static String narrower(String required, String allowed) {
    return sorted(required).equals(sorted(allowed)) ? null : required;
  }

  private static boolean has(String chars, String all) {
    return all.chars().allMatch(c -> chars.indexOf(c) >= 0);
  }

  private static String symbols(String chars) {
    List<Character> found = new ArrayList<>();
    for (char c : chars.toCharArray()) {
      if (c == ' ' || StatedRules.PUNCTUATION.indexOf(c) >= 0)
        found.add(c);
    }
    StringBuilder out = new StringBuilder();
    found.forEach(out::append);
    return out.toString();
  }

  private static String sorted(String chars) {
    return chars.chars().sorted().collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
      .toString();
  }
}
