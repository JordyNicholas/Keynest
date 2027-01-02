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
  /** {@code acme.com} or {@code login.acme.co.uk}: labels with a dot between them, the last one of letters. */
  private static final String SITE = "(?:[\\p{L}\\p{N}](?:[\\p{L}\\p{N}-]{0,62})\\.){1,10}\\p{L}{2,24}";
  /** A letter or a digit before the @, perhaps with the other characters an address ends its name with. */
  private static final Pattern EMAIL = Pattern.compile("[\\p{L}\\p{N}][._%+'-]{0,10}@" + SITE);
  /** A scheme, {@code www.} or a site name with a path. */
  private static final Pattern LINK = Pattern
    .compile("[a-z][a-z0-9+.-]{1,20}://|(?<![\\p{L}\\p{N}])www\\.[\\p{L}\\p{N}]|" + SITE
      + "(?::\\d{1,5})?(?:/|[?#][\\p{L}\\p{N}])", Pattern.CASE_INSENSITIVE);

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
