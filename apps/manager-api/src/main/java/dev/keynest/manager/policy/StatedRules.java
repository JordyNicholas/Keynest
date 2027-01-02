package dev.keynest.manager.policy;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * What a website says about its password rules, as a few plain fields: read by a provider from pasted text (ADR-0039 §7)
 * or given by the owner in a form (ADR-0046 §2). Nobody but Keynest writes Password Rules from them, with
 * {@link #toRules()}, and the caller then checks the result ({@link CheckedRules}). Every field is fixed in shape; symbol
 * lists are only characters to choose from, and anything outside ASCII punctuation in them is dropped.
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
public record StatedRules(boolean found, Integer minLength, Integer maxLength, Use upper, Use lower, Use digit,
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
  public static final String PUNCTUATION = "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~";
  /** The most characters of a symbol list. */
  public static final int MAX_LIST = 200;
  private static final int MAX_LENGTH = 1024;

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

  /**
   * The same rules with only what counts, to show in a form (ADR-0046 §4): the lists hold each ASCII punctuation character
   * once and nothing else, and what another field makes pointless is gone. {@link #toRules()} answers the same for both.
   */
  public StatedRules tidied() {
    Use symbols = symbol;
    Symbols which = symbols == Use.NOT_ALLOWED ? Symbols.ANY : symbolsAllowed;
    String listed = which == Symbols.ANY ? null : text(punctuation(symbolsList));
    if (listed == null) {
      // Only listed symbols and none listed: no symbol at all. When one is required too, the fields contradict.
      if (which == Symbols.ONLY_LISTED && symbols == Use.ALLOWED)
        symbols = Use.NOT_ALLOWED;
      if (which != Symbols.ONLY_LISTED || symbols != Use.REQUIRED)
        which = Symbols.ANY;
    }
    boolean letter = letterRequired && !(upper == Use.REQUIRED && lower == Use.REQUIRED);
    boolean either = digitOrSymbolRequired && digit != Use.REQUIRED && symbols != Use.REQUIRED;
    boolean listCounts = symbols == Use.REQUIRED || either && symbols != Use.NOT_ALLOWED;
    return new StatedRules(found, minLength, maxLength, upper, lower, digit, symbols, letter, either, which, listed,
      listCounts ? text(punctuation(requiredSymbolsList)) : null, spaces, maxConsecutive);
  }

  private static String text(Set<Character> symbols) {
    StringBuilder text = new StringBuilder();
    symbols.forEach(text::append);
    return text.isEmpty() ? null : text.toString();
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
