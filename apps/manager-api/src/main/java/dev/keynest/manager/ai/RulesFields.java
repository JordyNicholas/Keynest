package dev.keynest.manager.ai;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * ADR-0039 §7: what a provider reads from a site's pasted rule text, as a few plain fields. The provider never writes
 * Password Rules; Keynest writes them from these fields with {@link #toRules()}, and the caller then checks them as it
 * checks any suggestion. Every field is fixed in shape; symbol lists are only characters to choose from, and anything
 * outside ASCII punctuation in them is dropped.
 *
 * @param found                 whether the text describes password rules at all
 * @param minLength             the shortest length the text allows, or {@code null}
 * @param maxLength             the longest length the text allows, or {@code null}
 * @param upper                 whether an uppercase letter is required, allowed or not allowed
 * @param lower                 the same for a lowercase letter
 * @param digit                 the same for a digit
 * @param symbol                the same for a symbol
 * @param letterRequired        whether a letter of either case is required
 * @param digitOrSymbolRequired whether a digit or a symbol, either one, is required
 * @param symbolsAllowed        which symbols may be used
 * @param symbolsList           the symbols that {@code symbolsAllowed} names, or {@code null}
 * @param requiredSymbolsList   the symbols a required symbol must come from, when narrower than those allowed
 * @param spaces                what the text says about spaces
 * @param maxConsecutive        the most times one character may repeat in a row, or {@code null}
 */
public record RulesFields(boolean found, Integer minLength, Integer maxLength, Use upper, Use lower, Use digit,
  Use symbol, boolean letterRequired, boolean digitOrSymbolRequired, Symbols symbolsAllowed, String symbolsList,
  String requiredSymbolsList, Spaces spaces, Integer maxConsecutive) {

  /** Whether one kind of character must, may or may not appear. */
  public enum Use {
    REQUIRED, ALLOWED, NOT_ALLOWED
  }

  /** Which symbols may be used. */
  public enum Symbols {
    ANY, ONLY_LISTED, ANY_EXCEPT_LISTED
  }

  /** What the text says about spaces. */
  public enum Spaces {
    ALLOWED, NOT_ALLOWED, NOT_MENTIONED
  }

  /** The 32 ASCII punctuation characters; with the space they make the Password Rules class {@code special}. */
  static final String PUNCTUATION = "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~";
  static final int MAX_LIST = 200;
  private static final int MAX_LENGTH = 1024;

  static final List<String> NAMES = List.of("rules_found", "min_length", "max_length", "uppercase", "lowercase",
    "digit", "symbol", "letter_of_either_case_required", "digit_or_symbol_required", "symbols_allowed", "symbols_list",
    "required_symbols_list", "spaces", "max_consecutive");

  /** The strict JSON schema every adapter sends: every field required, no others, nullable where it can be absent. */
  static Map<String, Object> schema() {
    Map<String, Object> use = Map.of("type", "string", "enum", List.of("required", "allowed", "not_allowed"));
    Map<String, Object> count = Map.of("type", List.of("integer", "null"));
    Map<String, Object> list = Map.of("type", List.of("string", "null"));
    var properties = new LinkedHashMap<String, Object>();
    properties.put("rules_found", Map.of("type", "boolean"));
    properties.put("min_length", count);
    properties.put("max_length", count);
    properties.put("uppercase", use);
    properties.put("lowercase", use);
    properties.put("digit", use);
    properties.put("symbol", use);
    properties.put("letter_of_either_case_required", Map.of("type", "boolean"));
    properties.put("digit_or_symbol_required", Map.of("type", "boolean"));
    properties.put("symbols_allowed",
      Map.of("type", "string", "enum", List.of("any", "only_listed", "any_except_listed")));
    properties.put("symbols_list", list);
    properties.put("required_symbols_list", list);
    properties.put("spaces", Map.of("type", "string", "enum", List.of("allowed", "not_allowed", "not_mentioned")));
    properties.put("max_consecutive", count);
    return Map.of("type", "object", "properties", properties, "required", NAMES, "additionalProperties", false);
  }

  /**
   * Reads the provider's object. Anything not exactly the schema's shape, or holding the key, is refused as
   * {@code AI_INVALID_OUTPUT}.
   */
  static RulesFields read(JsonNode result, ProviderCredential credential) {
    if (result == null || !result.isObject() || result.size() != NAMES.size())
      throw invalid();
    for (String name : NAMES) {
      if (!result.has(name))
        throw invalid();
    }
    return new RulesFields(bool(result, "rules_found"), count(result, "min_length"), count(result, "max_length"),
      choice(result, "uppercase", Use.class), choice(result, "lowercase", Use.class),
      choice(result, "digit", Use.class), choice(result, "symbol", Use.class),
      bool(result, "letter_of_either_case_required"), bool(result, "digit_or_symbol_required"),
      choice(result, "symbols_allowed", Symbols.class), list(result, "symbols_list", credential),
      list(result, "required_symbols_list", credential), choice(result, "spaces", Spaces.class),
      count(result, "max_consecutive"));
  }

  private static AiFailure invalid() {
    return new AiFailure(AiFailure.Code.AI_INVALID_OUTPUT);
  }

  private static boolean bool(JsonNode result, String name) {
    JsonNode value = result.get(name);
    if (!value.isBoolean())
      throw invalid();
    return value.booleanValue();
  }

  private static Integer count(JsonNode result, String name) {
    JsonNode value = result.get(name);
    if (value.isNull())
      return null;
    if (!value.isIntegralNumber() || !value.canConvertToInt())
      throw invalid();
    return value.intValue();
  }

  private static <E extends Enum<E>> E choice(JsonNode result, String name, Class<E> type) {
    JsonNode value = result.get(name);
    if (!value.isTextual())
      throw invalid();
    for (E constant : type.getEnumConstants()) {
      if (constant.name().equalsIgnoreCase(value.textValue()))
        return constant;
    }
    throw invalid();
  }

  private static String list(JsonNode result, String name, ProviderCredential credential) {
    JsonNode value = result.get(name);
    if (value.isNull())
      return null;
    if (!value.isTextual() || value.textValue().length() > MAX_LIST || credential.appearsIn(value.textValue()))
      throw invalid();
    return value.textValue();
  }

  /**
   * Keynest's own Password Rules for these fields, or {@code null} when there are none ({@code found} false) or the
   * fields contradict each other. The caller still checks the result with the parser and the policy schema.
   */
  public String toRules() {
    if (!found)
      return null;
    if (upper == null || lower == null || digit == null || symbol == null || symbolsAllowed == null || spaces == null)
      return null;
    if (minLength != null && (minLength < 1 || minLength > MAX_LENGTH)
      || maxLength != null && (maxLength < 1 || maxLength > MAX_LENGTH)
      || minLength != null && maxLength != null && minLength > maxLength
      || maxConsecutive != null && (maxConsecutive < 1 || maxConsecutive > MAX_LENGTH))
      return null;
    Set<Character> allowedSymbols = allowedSymbols();
    Set<Character> requiredSymbols = requiredSymbols(allowedSymbols);
    List<String> required = new ArrayList<>();
    if (upper == Use.REQUIRED)
      required.add("upper");
    if (lower == Use.REQUIRED)
      required.add("lower");
    if (letterRequired && !(upper == Use.REQUIRED && lower == Use.REQUIRED)) {
      List<String> letters = new ArrayList<>();
      if (upper != Use.NOT_ALLOWED)
        letters.add("upper");
      if (lower != Use.NOT_ALLOWED)
        letters.add("lower");
      if (letters.isEmpty())
        return null;
      required.add(String.join(", ", letters));
    }
    boolean eitherSatisfied = digit == Use.REQUIRED || symbol == Use.REQUIRED;
    if (digitOrSymbolRequired && !eitherSatisfied) {
      List<String> either = new ArrayList<>();
      if (digit != Use.NOT_ALLOWED)
        either.add("digit");
      if (symbol != Use.NOT_ALLOWED && hasPunctuation(requiredSymbols))
        either.add(set(requiredSymbols));
      if (either.isEmpty())
        return null;
      required.add(String.join(", ", either));
    }
    if (digit == Use.REQUIRED)
      required.add("digit");
    if (symbol == Use.REQUIRED) {
      if (!hasPunctuation(requiredSymbols))
        return null;
      required.add(set(requiredSymbols));
    }
    List<String> allowed = new ArrayList<>();
    if (upper != Use.NOT_ALLOWED)
      allowed.add("upper");
    if (lower != Use.NOT_ALLOWED)
      allowed.add("lower");
    if (digit != Use.NOT_ALLOWED)
      allowed.add("digit");
    if (!allowedSymbols.isEmpty())
      allowed.add(set(allowedSymbols));
    if (allowed.isEmpty())
      return null;
    StringBuilder rules = new StringBuilder();
    for (String part : required)
      rules.append("required: ").append(part).append("; ");
    rules.append("allowed: ").append(String.join(", ", allowed)).append("; ");
    if (maxConsecutive != null)
      rules.append("max-consecutive: ").append(maxConsecutive).append("; ");
    if (minLength != null)
      rules.append("minlength: ").append(minLength).append("; ");
    if (maxLength != null)
      rules.append("maxlength: ").append(maxLength).append("; ");
    return rules.toString().trim();
  }

  /** The symbols, and the space, that a password may use. The space follows only the {@code spaces} field. */
  private Set<Character> allowedSymbols() {
    Set<Character> symbols = new TreeSet<>();
    boolean space;
    if (symbol == Use.NOT_ALLOWED) {
      space = spaces == Spaces.ALLOWED;
    } else {
      Set<Character> listed = punctuation(symbolsList);
      space = switch (symbolsAllowed) {
        case ANY -> {
          for (char c : PUNCTUATION.toCharArray())
            symbols.add(c);
          yield spaces != Spaces.NOT_ALLOWED;
        }
        case ONLY_LISTED -> {
          symbols.addAll(listed);
          yield spaces == Spaces.ALLOWED;
        }
        case ANY_EXCEPT_LISTED -> {
          for (char c : PUNCTUATION.toCharArray()) {
            if (!listed.contains(c))
              symbols.add(c);
          }
          yield spaces != Spaces.NOT_ALLOWED;
        }
      };
    }
    if (space)
      symbols.add(' ');
    return symbols;
  }

  private static boolean hasPunctuation(Set<Character> symbols) {
    return symbols.stream().anyMatch(c -> c != ' ');
  }

  /**
   * Whether the fields say nothing at all: no length, nothing required, nothing forbidden and no repeat limit. Such an
   * answer is treated as no rules found, not as rules that allow anything.
   */
  public boolean saysNothing() {
    return minLength == null && maxLength == null && maxConsecutive == null && !letterRequired && !digitOrSymbolRequired
      && upper == Use.ALLOWED && lower == Use.ALLOWED && digit == Use.ALLOWED && symbol == Use.ALLOWED
      && symbolsAllowed == Symbols.ANY && spaces != Spaces.NOT_ALLOWED && requiredSymbolsList == null;
  }

  /** The symbols a required symbol comes from: the narrower list when given, otherwise every allowed symbol. */
  private Set<Character> requiredSymbols(Set<Character> allowedSymbols) {
    Set<Character> listed = punctuation(requiredSymbolsList);
    if (listed.isEmpty())
      return allowedSymbols;
    Set<Character> narrowed = new TreeSet<>(listed);
    if (symbolsAllowed != Symbols.ANY)
      narrowed.retainAll(allowedSymbols);
    return narrowed;
  }

  private static Set<Character> punctuation(String list) {
    Set<Character> found = new TreeSet<>();
    if (list == null)
      return found;
    for (char c : list.toCharArray()) {
      if (PUNCTUATION.indexOf(c) >= 0)
        found.add(c);
    }
    return found;
  }

  /** {@code special} for every symbol and the space; otherwise a custom set, {@code -} first and {@code ]} last. */
  private static String set(Set<Character> symbols) {
    if (symbols.size() == PUNCTUATION.length() + 1)
      return "special";
    StringBuilder set = new StringBuilder("[");
    if (symbols.contains('-'))
      set.append('-');
    for (char c : symbols) {
      if (c != '-' && c != ']')
        set.append(c);
    }
    return set.append(symbols.contains(']') ? "]]" : "]").toString();
  }
}
