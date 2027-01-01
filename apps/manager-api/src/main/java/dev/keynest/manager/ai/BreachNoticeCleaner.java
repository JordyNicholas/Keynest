package dev.keynest.manager.ai;

import java.text.Normalizer;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ADR-0045 §3: takes private details out of a pasted breach notice before anything can go to an AI provider: links,
 * email addresses, the owner's saved usernames, long numbers, anything shaped like a code or a password, and the name in
 * a greeting. Each becomes a placeholder such as {@code [link]}. Plain site names such as {@code acme.com} stay, because
 * the notice is about one.
 *
 * <p>
 * Cleaning a cleaned text changes nothing. The server relies on that: it sends a text only when cleaning it again gives
 * the same text, so what leaves is exactly what the owner saw. A name, a postal address or an unusual code can remain,
 * which is why the owner reads the text first.
 */
final class BreachNoticeCleaner {
  /** The text that would be sent, and what was taken out of it. */
  record Cleaned(String text, AiBreachNoticeService.Removed removed) {
    @Override
    public String toString() {
      return "Cleaned[redacted]";
    }
  }

  static final String LINK = "[link]";
  static final String EMAIL = "[email]";
  static final String USERNAME = "[username]";
  static final String NUMBER = "[number]";
  static final String CODE = "[code]";
  static final String NAME = "[name]";
  /** A number with this many digits or more is long: a phone, card, account or case number, or a one-time code. */
  static final int LONG_NUMBER = 6;
  /** Dates and years further back than this say nothing about a breach, and may be a date of birth. */
  static final int YEARS_BACK = 15;
  /** The part of a saved address before the @ is looked for on its own from this length. */
  private static final int LOCAL_PART = 4;
  private static final int MAX_PASSES = 5;

  private static final String PLACEHOLDER = "\\[(?:link|email|username|number|code|name)\\]";
  private static final Pattern PLACEHOLDERS = Pattern.compile(PLACEHOLDER);
  private static final String HOST = "(?:[\\p{L}\\p{N}][\\p{L}\\p{N}-]{0,62}\\.){1,10}\\p{L}{2,24}";
  private static final Pattern URL = rule("(?:[a-zA-Z][a-zA-Z0-9+.-]{1,20}://|"
    + "(?<![\\p{L}\\p{N}])(?i:mailto|tel|sms):(?=\\S)|(?<![\\p{L}\\p{N}])(?i:www)\\.)\\S+");
  private static final Pattern ADDRESS = rule("[^\\s@<>()\\[\\],;:\"']{1,128}@[^\\s@<>()\\[\\],;:\"']{1,255}");
  private static final Pattern SITE = rule(
    "(?<![\\p{L}\\p{N}_.-])(" + HOST + ")\\.?(?::\\d{1,5}(?!\\d))?([/?#]\\S*)?(?![\\p{L}\\p{N}_-])");
  private static final Pattern GREETING = rule("(?im:^([ >*]*(?:hi|hello|hey|dear|ol[áa]|oi|prezad[oa]|car[oa]|hola|"
    + "estimad[oa]|bonjour|cher|chère|hallo|liebe|lieber|sehr geehrter?|ciao|gentile),?[ ]+)"
    + "([^\\s,:!]{1,40}(?:[ ]+[^\\s,:!]{1,40}){0,3})(?=[ ]*(?:[,:!]|$)))");
  private static final String DAY_FIRST = "\\d{1,2}(?<by>[./-])\\d{1,2}\\k<by>(?:\\d{4}|\\d{2})";
  private static final String YEAR_FIRST = "\\d{4}(?<sep>[./-])\\d{1,2}\\k<sep>\\d{1,2}";
  /** A whole date, not a part of a longer number. */
  private static final Pattern DATE = Pattern.compile("(?<![\\d+(])(?<!\\d[ ./,-])(?:" + YEAR_FIRST + "|" + DAY_FIRST
    + "|\\d{1,2}/\\d{4}|\\d{4}-\\d{2})(?![./-]?\\d)(?! \\d{5})");
  private static final Pattern NUMBER_RUN = Pattern
    .compile("[+(]{0,2}\\d+(?:(?:[ ,]|[ ]?[./()*#\\u2010-\\u2015-]{1,3}[ ]?)\\d+)*");
  /** The last digits of a card or an identity number: "XXX-XX-5521", "**** 4242" or "ending in 4242". */
  private static final Pattern LAST_DIGITS = rule(
    "((?<![\\p{L}\\p{N}])[xX*•#][xX*•# .-]{1,30}|(?iu:(?<![\\p{L}\\p{N}])(?:"
      + "ending|ends|ended|terminad[oa]|terminando|final|finais)(?:[ ](?:in|with|em|con|en))?[ ]))\\d{2,5}(?!\\d)");
  private static final Pattern DATE_OR_NUMBER = rule("(" + DATE.pattern() + ")|(" + NUMBER_RUN.pattern() + ")");
  private static final Pattern YEAR_RANGE = Pattern.compile("(\\d{4})[ ]?[/\\u2010-\\u2015-][ ]?(\\d{4})");
  private static final Pattern OLD_YEAR = rule("(?<![\\p{L}\\p{N}])((?:19|20)\\d{2})(?![\\p{L}\\p{N}])");
  private static final Pattern SAID = rule(
    "(?iu:(?<![\\p{L}\\p{N}])((?:password|passcode|passphrase|pin|code|otp|token|"
      + "senha|código|contraseña|mot de passe|passwort|kennwort)(?:[ ]?[:=][ ]?\\n?|[ ](?:is|was|é|es|est|ist)[ ]?:?\\s))"
      + "([\"'\\u2018-\\u201f]?\\S{3,128}))");
  private static final Pattern WORD = rule("[\\p{L}\\p{N}][\\p{L}\\p{N}_+=~$%^*#-]{5,}");
  /** Dates such as 3-Mar-2026, and hashing and encryption methods: a notice may hold them, and they look like codes. */
  private static final Pattern ORDINARY = Pattern.compile(
    "(?iu)\\d{1,2}(?:st|nd|rd|th)?-\\p{L}{3,12}-(?:\\d{2}|\\d{4})|(?:hmac-|pbkdf2-?(?:with-?)?)?(?:sha-?\\d(?:-?\\d{3})?|sha-?\\d{3}|md5|aes-?\\d{3}(?:-[a-z]{3})?|"
      + "rsa-?\\d{4}|pbkdf2|argon2id?|bcrypt|scrypt)");

  private final List<String> usernames;
  private final int year;
  private int links, emails, names, numbers, codes, people;

  private BreachNoticeCleaner(List<String> usernames, int year) {
    this.usernames = usernames;
    this.year = year;
  }

  /**
   * The text with private details taken out, or {@code null} when it can't be cleaned to a stable text.
   *
   * @param saved the owner's saved usernames and own account address
   * @param today to tell a recent date, which a notice needs, from one that may be a date of birth
   */
  static Cleaned clean(String pasted, SavedUsernames.Names saved, LocalDate today) {
    var cleaner = new BreachNoticeCleaner(folded(saved.names()), today.getYear());
    String text = plain(pasted);
    for (int pass = 0; pass < MAX_PASSES; pass++) {
      String next = plain(cleaner.pass(text));
      if (next.equals(text))
        return new Cleaned(text, cleaner.removed());
      text = next;
    }
    return null;
  }

  private AiBreachNoticeService.Removed removed() {
    return new AiBreachNoticeService.Removed(links, emails, names, numbers, codes, people);
  }

  /**
   * One form for every character: no invisible characters, which newsletters use and which could split an address or a
   * username in two, no control characters but line breaks, and ordinary letters for their look-alike forms.
   */
  static String plain(String pasted) {
    String composed = Normalizer.normalize(pasted, Normalizer.Form.NFKC).replace("\r\n", "\n");
    StringBuilder kept = new StringBuilder(composed.length());
    composed.codePoints().forEach(c -> {
      int type = Character.getType(c);
      if (c == '\n' || c == '\r' || c == 0x85 || c == 0x2028 || c == 0x2029)
        kept.append('\n');
      else if (c == '\t' || type == Character.SPACE_SEPARATOR)
        kept.append(' ');
      else if (type == Character.DECIMAL_DIGIT_NUMBER)
        kept.append(Character.digit(c, 10));
      else if (type != Character.CONTROL && type != Character.FORMAT && type != Character.SURROGATE
        && type != Character.PRIVATE_USE && type != Character.UNASSIGNED && c != 0x034f
        && !(c >= 0xfe00 && c <= 0xfe0f))
        kept.appendCodePoint(c);
    });
    // Taking characters out can leave letters that compose with each other; the second round settles them.
    return Normalizer.normalize(kept, Normalizer.Form.NFKC).replaceAll(" {2,}", " ").replaceAll(" ?\n ?", "\n")
      .replaceAll("\n{3,}", "\n\n").strip();
  }

  private String pass(String text) {
    String next = replace(URL, text, found -> {
      links++;
      return LINK;
    });
    next = replace(ADDRESS, next, found -> {
      emails++;
      return EMAIL;
    });
    next = replace(SITE, next, this::site);
    next = withoutUsernames(next);
    next = replace(GREETING, next, found -> {
      if (PLACEHOLDERS.matcher(found.group(2)).matches())
        return found.group();
      people++;
      return found.group(1) + NAME;
    });
    next = replace(LAST_DIGITS, next, found -> {
      numbers++;
      return found.group(1) + NUMBER;
    });
    next = replace(DATE_OR_NUMBER, next, this::number);
    next = replace(OLD_YEAR, next, found -> {
      if (recent(Integer.parseInt(found.group(1))))
        return found.group();
      numbers++;
      return NUMBER;
    });
    next = replace(SAID, next, this::said);
    return replace(WORD, next, this::word);
  }

  private static Pattern rule(String pattern) {
    return Pattern.compile("(?<kept>" + PLACEHOLDER + ")|(?:" + pattern + ")");
  }

  private interface Replacement {
    /** The text in place of a match; the match itself to leave it. Group numbers are the rule's own. */
    String of(Found found);
  }

  /** A rule's match with the groups counted from the rule, not from the placeholder group before it. */
  private record Found(MatchResult match) {
    String group() {
      return match.group();
    }

    String group(int index) {
      return match.group(index + 1);
    }
  }

  /** Every match replaced, except the placeholders already in the text, which no rule touches. */
  private static String replace(Pattern rule, String text, Replacement replacement) {
    Matcher matcher = rule.matcher(text);
    StringBuilder out = new StringBuilder(text.length());
    int from = 0;
    while (matcher.find()) {
      out.append(text, from, matcher.start())
        .append(matcher.group("kept") != null ? matcher.group() : replacement.of(new Found(matcher.toMatchResult())));
      from = matcher.end();
    }
    return out.append(text, from, text.length()).toString();
  }

  /** A plain site name stays. One with a path, a port or a question, or one shaped like a tracking address, goes. */
  private String site(Found found) {
    String host = found.group(1);
    String all = found.group();
    boolean plain = all.equals(host) || all.equals(host + ".");
    String[] labels = host.split("\\.");
    if (plain && labels.length <= 3) {
      boolean ordinary = true;
      for (String label : labels)
        ordinary &= label.length() <= 24 && !codeShaped(label);
      if (ordinary)
        return all;
    }
    links++;
    return LINK;
  }

  /**
   * Every saved username out of the text, whole words only when it is letters alone: "mail" stays in "email". One with a
   * digit or a sign in it goes wherever it stands.
   */
  private String withoutUsernames(String text) {
    String current = text;
    String folded = fold(text);
    for (String username : usernames) {
      if (!folded.contains(username))
        continue;
      current = withoutUsername(current, folded, username);
      folded = fold(current);
    }
    return current;
  }

  private String withoutUsername(String text, String folded, String username) {
    boolean letters = username.chars().allMatch(Character::isLetter);
    Matcher placeholders = PLACEHOLDERS.matcher(text);
    boolean held = placeholders.find();
    StringBuilder out = new StringBuilder(text.length());
    int from = 0;
    for (int at = folded.indexOf(username); at >= 0; at = folded.indexOf(username, at)) {
      int end = at + username.length();
      while (held && placeholders.end() <= at)
        held = placeholders.find();
      if (held && end > placeholders.start()) {
        at = placeholders.end();
      } else if (letters && !(edge(text, at - 1) && edge(text, end))) {
        at++;
      } else {
        out.append(text, from, at).append(USERNAME);
        names++;
        from = end;
        at = end;
      }
    }
    return out.append(text, from, text.length()).toString();
  }

  private static boolean edge(String text, int index) {
    return index < 0 || index >= text.length() || !Character.isLetterOrDigit(text.charAt(index));
  }

  private String number(Found found) {
    String text = found.group();
    if (found.group(1) != null ? recentDate(text) : digits(text) < LONG_NUMBER || spareYear(text) || yearRange(text))
      return text;
    numbers++;
    // A bracket opened just before the number closes after it, outside the match.
    return text.startsWith("(") && !text.contains(")") ? "(" + NUMBER : NUMBER;
  }

  private static long digits(String text) {
    return text.chars().filter(c -> c >= '0' && c <= '9').count();
  }

  /** "2026 40" in "In 2026 40 million accounts": a year beside another short number, not one long number. */
  private boolean spareYear(String run) {
    String[] parts = run.split(" ");
    if (parts.length < 2)
      return false;
    return year(parts[0]) && digits(run) - 4 < LONG_NUMBER
      || year(parts[parts.length - 1]) && digits(run) - 4 < LONG_NUMBER;
  }

  private boolean yearRange(String run) {
    Matcher range = YEAR_RANGE.matcher(run);
    return range.matches() && year(range.group(1)) && year(range.group(2));
  }

  private boolean year(String text) {
    return text.matches("[0-9]{4}") && recent(Integer.parseInt(text));
  }

  private boolean recent(int value) {
    return value >= year - YEARS_BACK && value <= year + 1;
  }

  private boolean recentDate(String text) {
    String[] parts = text.split("[./-]");
    int[] values = new int[parts.length];
    for (int i = 0; i < parts.length; i++)
      values[i] = Integer.parseInt(parts[i]);
    if (parts.length == 2) {
      boolean yearFirst = parts[0].length() == 4;
      int month = yearFirst ? values[1] : values[0];
      return month >= 1 && month <= 12 && recent(yearFirst ? values[0] : values[1]);
    }
    if (parts[0].length() == 4)
      return recent(values[0]) && calendarDay(values[0], values[1], values[2]);
    int full = parts[2].length() == 4 ? values[2] : century(values[2]);
    return recent(full) && (calendarDay(full, values[0], values[1]) || calendarDay(full, values[1], values[0]));
  }

  private int century(int two) {
    int guess = year / 100 * 100 + two;
    return guess > year + 1 ? guess - 100 : guess;
  }

  private static boolean calendarDay(int year, int month, int day) {
    try {
      LocalDate.of(year, month, day);
      return true;
    } catch (DateTimeException notADay) {
      return false;
    }
  }

  /** What follows "password:" or "your code is": the thing itself, unless it is an ordinary word after "is". */
  private String said(Found found) {
    String before = found.group(1);
    String value = found.group(2);
    String bare = value.replaceAll("[.,;:!?)\"'\\u2018-\\u201f]+$", "");
    if (PLACEHOLDERS.matcher(value).lookingAt())
      return found.group();
    boolean named = before.indexOf(':') >= 0 || before.indexOf('=') >= 0;
    if (bare.isEmpty() || !named && bare.chars().skip(1).allMatch(c -> Character.isLowerCase(c) || c == '-'))
      return found.group();
    codes++;
    return before + CODE + value.substring(bare.length());
  }

  private String word(Found found) {
    String word = found.group();
    if (!codeShaped(word))
      return word;
    codes++;
    return CODE;
  }

  /**
   * Whether a word looks made up by a machine: letters and digits in turns, a very long run, or capitals all over. A
   * brand such as 23andMe or Office365, where they change once, isn't.
   */
  static boolean codeShaped(String word) {
    if (word.length() < 6 || ORDINARY.matcher(word).matches())
      return false;
    int turns = 0, humps = 0;
    boolean letters = false, digits = false;
    int last = 0;
    for (int i = 0; i < word.length(); i++) {
      char c = word.charAt(i);
      int kind = Character.isDigit(c) ? 2 : Character.isLetter(c) ? 1 : 0;
      letters |= kind == 1;
      digits |= kind == 2;
      if (kind != 0) {
        if (last != 0 && last != kind)
          turns++;
        last = kind;
      }
      if (i > 0 && Character.isUpperCase(c) && Character.isLowerCase(word.charAt(i - 1)))
        humps++;
    }
    if (letters && digits)
      return turns >= 2 || word.length() >= 16;
    return word.length() >= 32 && word.indexOf('-') < 0 || humps >= 4;
  }

  /** The usernames as {@link #plain} writes text and {@link #fold} folds it, the longest first. */
  private static List<String> folded(Collection<String> saved) {
    Set<String> all = new LinkedHashSet<>();
    for (String name : saved) {
      if (name == null)
        continue;
      String folded = fold(plain(name));
      if (folded.isEmpty())
        continue;
      all.add(folded);
      // "Hello jordy" in a notice to jordy@example.com: the part before the @ is as telling as the address.
      int at = folded.indexOf('@');
      if (at >= LOCAL_PART)
        all.add(folded.substring(0, at));
    }
    return all.stream()
      .sorted(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder())).toList();
  }

  /** Lower case, one character for each, so positions stay the same. */
  static String fold(String text) {
    char[] folded = text.toCharArray();
    for (int i = 0; i < folded.length; i++)
      folded[i] = Character.toLowerCase(Character.toUpperCase(folded[i]));
    return new String(folded);
  }
}
