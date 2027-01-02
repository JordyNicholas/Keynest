package dev.keynest.manager.ai;

import java.text.Normalizer;
import java.util.regex.Pattern;

/**
 * ADR-0046 §4: which pasted errors may go to a provider. A text with an email address or a link is refused, so the owner
 * takes it out; a plain site name such as {@code acme.com} may stay. The breach cleaner's wider patterns aren't used
 * here, because they take a list of symbols such as {@code !@#.} for an address. Manager Web has the same rules in
 * {@code read-error.ts}; both are tested with {@code read-error-examples.json}.
 */
final class PastedError {
  /** The most characters of an error: one is short, and the limit stops a whole page from being pasted by accident. */
  static final int MAX_LENGTH = 1_000;
  private static final String LABELS = "(?:[\\p{L}\\p{N}](?:[\\p{L}\\p{N}-]{0,62})\\.){1,10}";
  /** {@code acme.com} or {@code login.acme.co.uk}: labels with a dot between them, the last one of letters. */
  private static final String SITE = LABELS + "\\p{L}{2,24}";
  /** The same, but not {@code characters.Uppercase}, which is two sentences without a space; or an IP address. */
  private static final String HOST = "(?:" + LABELS
    + "(?:[\\p{Ll}\\p{Lo}]{2,24}|\\p{Lu}{2,24}|\\p{Lu}\\p{Ll}{1,2})|(?:\\d{1,3}\\.){3}\\d{1,3})(?![\\p{L}\\p{N}])";
  /** A letter or a digit before the @, perhaps with the other characters an address ends its name with. */
  private static final Pattern EMAIL = Pattern.compile("[\\p{L}\\p{N}][._%+'-]{0,10}@" + SITE);
  /** A scheme, {@code www.}, or a site name or an IP address with a path. */
  private static final Pattern LINK = Pattern.compile("[a-zA-Z][a-zA-Z0-9+.-]{1,20}://"
    + "|(?<![\\p{L}\\p{N}])[wW]{3}\\.[\\p{L}\\p{N}]|" + HOST + "(?::\\d{1,5})?(?:/|[?#][\\p{L}\\p{N}])");

  private PastedError() {
  }

  static boolean acceptable(String text) {
    return text != null && text.length() <= MAX_LENGTH && AiRulesSuggestionService.acceptable(text)
      && !holdsAddress(text);
  }

  static boolean holdsAddress(String text) {
    String plain = Normalizer.normalize(text, Normalizer.Form.NFKC).replaceAll("\\p{Cf}", "");
    return EMAIL.matcher(plain).find() || LINK.matcher(plain).find();
  }
}
