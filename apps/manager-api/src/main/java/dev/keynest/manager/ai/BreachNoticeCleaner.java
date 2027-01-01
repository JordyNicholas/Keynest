package dev.keynest.manager.ai;

import java.text.Normalizer;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.BitSet;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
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
  /** A saved username of letters alone is taken out of the middle of a word from this length. */
  private static final int ANYWHERE = 8;
  private static final int MAX_PASSES = 5;

  private static final String PLACEHOLDER = "\\[(?:link|email|username|number|code|name)\\]";
  private static final Pattern PLACEHOLDERS = Pattern.compile(PLACEHOLDER);
  private static final String HOST = "(?:[\\p{L}\\p{N}][\\p{L}\\p{N}_-]{0,62}\\.){1,10}(?:\\p{L}{2,24}|(?i:xn--)[a-zA-Z0-9-]{2,59})";
  /** What starts like a whole date, in digits. */
  private static final String SOME_DATE = "(?:\\d{1,2}[./-]\\d{1,2}[./-](?:\\d{4}|\\d{2})|\\d{1,2}[./-]\\d{4}|\\d{4}[./-]\\d{1,2}(?:[./-]\\d{1,2})?)(?![./-]?\\d)";
  /** The rest of a link that a line break cut in two: a next line that starts with more of an address or a long code. */
  private static final String NEXT_LINE = "(?:\\n(?!" + SOME_DATE + "|" + PLACEHOLDER
    + ")(?=[^\\s=&%/?#_]{0,200}[=&%?#_]|\\S{20,}+(?:\\n|$)|(?=\\S{0,60}\\d)\\S{8,}+(?:\\n|$))\\S++)*+";
  private static final Pattern URL = rule("(?:[a-zA-Z][a-zA-Z0-9+.-]{1,20}://|"
    + "(?<![\\p{L}\\p{N}])(?i:mailto|tel|sms):(?=\\S)|(?<![\\p{L}\\p{N}])(?i:www)\\.)\\S++" + NEXT_LINE);
  /** An address in one piece, or with a space or a line break around its @ when a site name follows. */
  private static final Pattern ADDRESS = rule("[^\\s@<>()\\[\\],;:\"']{1,128}@[^\\s@<>()\\[\\],;:\"']{1,255}"
    + "|[\\p{L}\\p{N}._%+'*-]{1,128}[ \\n]{0,2}@[ \\n]{0,2}" + HOST
    + "|(?<![\\p{L}\\p{N}])[\\p{L}\\p{N}._%+-]{1,64}[ \\n](?i:at|arroba)[ \\n][\\p{L}\\p{N}-]{1,63}"
    + "(?:[ \\n](?i:dot|ponto|punto)[ \\n][\\p{L}\\p{N}-]{1,63}){1,4}");
  private static final Pattern SITE = rule("(?<![\\p{L}\\p{N}])(" + HOST
    + ")\\.?(?::\\d{1,5}(?!\\d))?((?:[/?#\\\\]\\S*+|;\\S++|\\n/\\S++)" + NEXT_LINE + ")?(?![\\p{L}\\p{N}_-])");
  /** A link to a machine without a site name: an IP address, or any name with a port and a path. */
  private static final Pattern MACHINE = rule(
    "(?<![\\p{L}\\p{N}.])(?:\\d{1,3}(?:\\.\\d{1,3}){3}(?::\\d{1,5})?|(?i:localhost)(?::\\d{1,5})?"
      + "|[\\p{L}][\\p{L}\\p{N}-]{0,62}:(?!" + SOME_DATE + ")\\d{2,5})[/?#]\\S++" + NEXT_LINE);
  private static final Pattern GREETING = rule(
    "(?imu:^([ *]*(?:hi|hello|hey|dear|ol[áa]|oi|prezad[oa]s?|car[oa]s?|hola|"
      + "estimad[oa]|bonjour|cher|chère|hallo|liebe|lieber|sehr geehrter?|guten tag|ciao|gentile|good (?:morning|afternoon|evening)|"
      + "bom dia|boa (?:tarde|noite)|buen(?:os|as) (?:d[íi]as|tardes|noches))(?:[(/][aor]s?\\)?)?,?[ ]+)"
      + "((?:(?:mr|mrs|ms|mx|miss|dr|sr|sra|srta|dona|and|e|y|&)\\.?[ ]+){0,4}[^\\s,:!]{1,40}(?:[ ]+[^\\s,:!]{1,40}){0,3}(?:[ ]+(?-i:\\p{Lu}[^\\s,:!]{0,39}|d[aeo]s?|del|la|e|y|van|von|der|di)){0,3})(?=[ ]*(?:[,:!]|$)))");
  /** "Dear Acme customer" names no person, and may be where the company is named. */
  private static final Pattern ANYONE = Pattern.compile(
    "(?iu).*(?<!\\p{L})(?:customers?|members?|users?|clients?|subscribers?|all|everyone|there|clientes?|usu[áa]ri[oa]s?|tod[oa]s)");
  private static final String DAY_FIRST = "\\d{1,2}(?<by>[./-])\\d{1,2}\\k<by>(?:\\d{4}|\\d{2})";
  private static final String YEAR_FIRST = "\\d{4}(?<sep>[./-])\\d{1,2}\\k<sep>\\d{1,2}";
  /** A date in digits with its day, month and year: it is one even right after another number, as in a table or a list. */
  private static final String FULL_DATE = "(?:\\d{1,2}[./-]\\d{1,2}[./-]\\d{4}|\\d{1,2}/\\d{1,2}/\\d{2}|\\d{4}[./-]\\d{1,2}[./-]\\d{1,2})(?![./-]?\\d)";
  /** A month by its name and the year after it, which a number behind them must not take along. */
  private static final String NAMED_DATE = "(?iu:(?<!\\p{L})(?:jan(?:uary|eiro|uar|vier|ero)?|feb(?:ruary|ruar|rero)?|fev(?:ereiro)?|f\u00e9v(?:rier)?"
    + "|ene(?:ro)?|mar(?:ch|\u00e7o|zo|s)?|m\u00e4rz|apr(?:il|ile)?|abr(?:il)?|avr(?:il)?|may|mai[o]?|mayo|maggio|jun[ei]?|jun(?:ho|io)|juin|jul[yi]?|jul(?:ho|io)"
    + "|juillet|aug(?:ust)?|ago(?:sto)?|ao\u00fbt|sept?(?:ember|iembre|embre)?|set(?:embro|tembre)?|oct(?:ober|ubre|obre)?|out(?:ubro)?|okt(?:ober)?"
    + "|nov(?:ember|embro|iembre|embre)?|dec(?:ember)?|dez(?:ember|embro)?|dic(?:iembre|embre)?|d\u00e9c(?:embre)?)\\.?(?: del?)?[ \\n]"
    + "(?:\\d{1,2}(?:st|nd|rd|th)?,?[ \\n])?)20\\d{2}(?!\\d)";
  /** A whole date, not a part of a longer number. */
  private static final Pattern DATE = Pattern.compile("(?<![\\d+(])(?<!\\d[./,-])(?:(?<!\\d )|(?=" + FULL_DATE + "))(?:"
    + YEAR_FIRST + "|" + DAY_FIRST
    + "|\\d{1,2}/\\d{4}|\\d{4}-\\d{2})(?![./-]?\\d)(?:(?! \\d{5})|(?<=[./-]\\d{1,2}[./-]\\d{4}|\\d{4}[./-]\\d{1,2}[./-]\\d{1,2}))");
  private static final Pattern NUMBER_RUN = Pattern.compile(
    "[+(]{0,2}\\d++(?:(?:[ ,\\n]|(?<=\\d{3})[,;][ \\n](?=\\d{3})|[:;'=](?=\\d{3})|[ \\n]?[./()*#|_~\\u00b7\\u2022\\u2010-\\u2015\\u2212-]{1,3}[ \\n]?)(?!(?<=[ \\n])"
      + FULL_DATE + ")\\d++)*+");
  /** The last digits of a card or an identity number: "XXX-XX-5521", "**** 4242" or "ending in 4242". */
  private static final Pattern LAST_DIGITS = rule(
    "((?<![\\p{L}\\p{N}])[xX*\\u2022#]{2}[xX*\\u2022# .\\n-]{0,28}|\\.{3}|(?iu:(?<![\\p{L}\\p{N}])(?:"
      + "(?:ending|ends|terminad[oa]|terminando|final|finais)(?:[ \\n](?:in|with|em|con|en))?"
      + "|(?:last|\u00faltimos|final)[ \\n](?:four|4|quatro|cuatro)(?:[ \\n](?:digits|numbers|d\u00edgitos|n\u00fameros))?"
      + "(?:[ \\n](?:are|is|were|s\u00e3o|son))?):?[ \\n]))(?!" + SOME_DATE
      + "|\\d{1,3},\\d{3})(\\d{3,5})(?!\\d|[.\\-/]\\d| (?!" + FULL_DATE + ")\\d{3})");
  private static final Pattern DATE_OR_NUMBER = rule(
    NAMED_DATE + "|(" + DATE.pattern() + ")|(" + NUMBER_RUN.pattern() + ")");
  /** A year at the start or the end of a run, set apart from the rest by a space or a line break. */
  private static final Pattern YEAR_FIRST_IN_RUN = Pattern.compile("(?s)(\\d{4})([^\\d]*[ \\n][^\\d]*)(.+)");
  private static final Pattern YEAR_LAST_IN_RUN = Pattern.compile("(?s)(.*\\d[^\\d ]*?)([^\\d]*[ \\n][^\\d]*)(\\d{4})");
  private static final Pattern YEARS = Pattern.compile("\\d{4}(?:[ ,\\n/\\u2010-\\u2015-]{1,3}\\d{4})++");
  private static final Pattern OLD_YEAR = rule("(?<![\\p{L}\\p{N}])((?:19|20)\\d{2})(?![\\p{L}\\p{N}])");
  private static final Pattern SAID = rule(
    "(?iu:(?<![\\p{L}\\p{N}])((?:password|passcode|passphrase|pin|code|otp|token|"
      + "senha|código|contraseña|mot de passe|passwort|kennwort)(?:[ ]?[:=][ ]?\\n{0,2}|[ ](?:is|was|é|es|est|ist)[ ]?:?\\s))"
      + "([\"'\\u2018-\\u201f]?\\S{3,128}))");
  /** What a list of exposed data says after "Password:" instead of one. */
  private static final Set<String> NO_CODE = Set.of("not", "no", "non", "none", "never", "yes", "encrypted", "hashed",
    "exposed", "affected", "n\u00e3o", "nao", "nunca", "sim", "nicht", "criptografada", "expuesta", "exposta");
  private static final Pattern WORD = rule("[\\p{L}\\p{N}][\\p{L}\\p{N}_+=~$%^*#-]{5,}");
  /** Dates such as 3-Mar-2026, and hashing and encryption methods: a notice may hold them, and they look like codes. */
  private static final Pattern ORDINARY = Pattern.compile(
    "(?iu)\\d{4}-\\d{2}-\\d{2}T\\d{2}|\\d{1,2}(?:st|nd|rd|th)?-\\p{L}{3,12}-(?:\\d{2}|\\d{4})|(?:hmac-|pbkdf2-?(?:with-?)?)?(?:sha-?\\d(?:-?\\d{3})?|sha-?\\d{3}|md5|aes-?\\d{3}(?:-[a-z]{3})?|"
      + "rsa-?\\d{4}|pbkdf2|argon2id?|bcrypt|scrypt)");

  /** The names of the characters from U+00C0 to U+00FF in HTML, in order. */
  private static final String LATIN = "Agrave Aacute Acirc Atilde Auml Aring AElig Ccedil Egrave Eacute Ecirc Euml Igrave "
    + "Iacute Icirc Iuml ETH Ntilde Ograve Oacute Ocirc Otilde Ouml times Oslash Ugrave Uacute Ucirc Uuml Yacute THORN szlig "
    + "agrave aacute acirc atilde auml aring aelig ccedil egrave eacute ecirc euml igrave iacute icirc iuml eth ntilde "
    + "ograve oacute ocirc otilde ouml divide oslash ugrave uacute ucirc uuml yacute thorn yuml";
  private static final Map<String, String> NAMED = named();
  private static final Pattern ENTITY = Pattern.compile("&(?:#(\\d{1,7})|#[xX]([0-9a-fA-F]{1,6})|([a-zA-Z]{2,8}));");
  /** Tags inside a line, then table cells, then the ones that start a new line. */
  private static final Pattern TAG = Pattern
    .compile("(?i)</?(?:(wbr|span|b|i|u|s|em|strong|font|a|small|big|sup|sub|code|mark|img|o:p)|(td|th)|"
      + "(?:p|div|br|hr|tr|table|tbody|thead|ul|ol|li|h[1-6]|html|head|body|title|center|section|blockquote|pre))(?:[ \\n/][^<>]*+)?>");
  private static final Pattern QUOTED = Pattern.compile("(?m)^[ ]?(?:>[ ]?+)++");
  /** "(at)" and "[dot]", which hide an address or a link from programs. */
  private static final Pattern HIDDEN_SIGN = Pattern
    .compile("\\s?[\\[({]\\s?(?:((?i:at|arroba)|@)|(?i:dot|ponto|punto)|\\.)\\s?[\\])}]\\s?");

  /** "COVID-19-related": words and short numbers, no mix of the two between dashes. */
  private static final Pattern DASHED = Pattern.compile("(?:\\p{L}{2,}|\\d{1,2})(?:-(?:\\p{L}{3,}+|\\d{1,2}))++");
  /** The start of an address that names a mailbox and not a person; the whole address still goes. */
  private static final Set<String> MAILBOXES = Set.of("info", "mail", "email", "contact", "support", "hello", "admin",
    "account", "accounts", "service", "security", "user", "team", "office", "sales", "billing", "help", "news",
    "contato", "suporte", "noreply", "no-reply", "password", "data", "breach");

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

  private static Map<String, String> named() {
    Map<String, String> named = new HashMap<>(Map.of("amp", "&", "nbsp", " ", "commat", "@", "period", ".", "sol", "/",
      "colon", ":", "lowbar", "_", "hyphen", "-", "apos", "'", "quot", "\""));
    named.putAll(Map.of("lt", "<", "gt", ">", "shy", "", "zwj", "", "zwnj", "", "ndash", "\u2013", "mdash", "\u2014",
      "lsquo", "\u2018", "rsquo", "\u2019", "middot", "\u00b7"));
    String[] latin = LATIN.split(" ");
    for (int i = 0; i < latin.length; i++)
      named.put(latin[i], Character.toString(0xc0 + i));
    return Map.copyOf(named);
  }

  /** HTML's way of writing a character, such as {@code &#64;} for @, as the character. */
  private static String written(String pasted) {
    if (pasted.indexOf('&') < 0)
      return pasted;
    return ENTITY.matcher(pasted).replaceAll(entity -> {
      String name = entity.group(3);
      if (name != null)
        return Matcher.quoteReplacement(
          NAMED.getOrDefault(name, NAMED.getOrDefault(name.toLowerCase(Locale.ROOT), entity.group())));
      int code = entity.group(1) != null ? Integer.parseInt(entity.group(1)) : Integer.parseInt(entity.group(2), 16);
      return Character.isValidCodePoint(code) ? Matcher.quoteReplacement(Character.toString(code)) : "";
    });
  }

  /**
   * One form for every character: no invisible characters, which newsletters use and which could split an address or a
   * username in two, no control characters but line breaks, and ordinary letters for their look-alike forms.
   */
  static String plain(String pasted) {
    String composed = Normalizer.normalize(written(pasted), Normalizer.Form.NFKC).replace("\r\n", "\n");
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
    String one = Normalizer.normalize(kept, Normalizer.Form.NFKC);
    // Pasted HTML: a tag inside a value would hide it, and a tag around a paragraph hides where a line starts.
    if (one.indexOf('<') >= 0)
      one = TAG.matcher(one).replaceAll(tag -> tag.group(1) != null ? "" : tag.group(2) != null ? " " : "\n");
    // So do the marks of a quoted or forwarded message.
    return HIDDEN_SIGN.matcher(QUOTED.matcher(one).replaceAll("")).replaceAll(sign -> sign.group(1) != null ? "@" : ".")
      .replaceAll(" {2,}", " ").replaceAll(" ?\n ?", "\n").replaceAll("\n{3,}", "\n\n").strip();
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
    next = replace(MACHINE, next, found -> {
      links++;
      return LINK;
    });
    next = withoutUsernames(next);
    next = replace(GREETING, next, found -> {
      if (PLACEHOLDERS.matcher(found.group(2)).matches() || ANYONE.matcher(found.group(2)).matches())
        return found.group();
      people++;
      return found.group(1) + NAME;
    });
    next = replace(LAST_DIGITS, next, found -> {
      // "An access ending in 2026", or the year in bold; a longer row of signs before it hides a card's first digits.
      if (year(found.group(2)) && !found.group(1).matches("(?s).*[xX*\\u2022#]{3}.*|\\.{3}"))
        return found.group();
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
   * Every saved username out of the text, wherever a line break or another kind of dash or apostrophe stands in it. A
   * short one of letters alone goes as a whole word only: "mail" stays in "email". One with a digit or a sign in it, or
   * with {@value #ANYWHERE} letters or more, goes wherever it stands.
   */
  private String withoutUsernames(String text) {
    // The text as usernames are compared, without white space, and where each of its characters stands.
    StringBuilder dense = new StringBuilder(text.length());
    int[] place = new int[text.length()];
    String alike = alike(text);
    for (int i = 0; i < text.length(); i++) {
      if (!Character.isWhitespace(alike.charAt(i))) {
        place[dense.length()] = i;
        dense.append(alike.charAt(i));
      }
    }
    String compared = dense.toString();
    var taken = new BitSet(text.length());
    Matcher placeholders = PLACEHOLDERS.matcher(text);
    while (placeholders.find())
      taken.set(placeholders.start(), placeholders.end());
    TreeMap<Integer, Integer> spans = new TreeMap<>();
    for (String username : usernames) {
      String wanted = username.replace(" ", "");
      for (int at = compared.indexOf(wanted); at >= 0; at = compared.indexOf(wanted, at + 1)) {
        int from = place[at];
        int to = place[at + wanted.length() - 1] + 1;
        int next = taken.nextSetBit(from);
        if (next >= 0 && next < to || !reads(text, from, to, username))
          continue;
        taken.set(from, to);
        spans.put(from, to);
      }
    }
    StringBuilder out = new StringBuilder(text.length());
    int from = 0;
    for (var span : spans.entrySet()) {
      out.append(text, from, span.getKey()).append(USERNAME);
      names++;
      from = span.getValue();
    }
    return out.append(text, from, text.length()).toString();
  }

  /** Whether the text from {@code from} to {@code to}, equal to the username but for white space, is that username. */
  private static boolean reads(String text, int from, int to, String username) {
    boolean letters = username.chars().allMatch(c -> Character.isLetter(c) || c == ' ');
    if (letters && username.length() < ANYWHERE && !(edge(text, from) && edge(text, to)))
      return false;
    int at = 0;
    for (int i = from; i < to; i++) {
      if (!Character.isWhitespace(text.charAt(i))) {
        while (at < username.length() && username.charAt(at) == ' ')
          at++;
        at++;
        continue;
      }
      // A line can break anywhere. A space belongs there, or stands beside a sign: "jo - 77" for jo-77.
      boolean between = at < username.length() && username.charAt(at) == ' ';
      boolean sign = !Character.isLetterOrDigit(username.charAt(at - 1))
        || at < username.length() && !Character.isLetterOrDigit(username.charAt(at));
      if (text.charAt(i) != '\n' && !between && !sign)
        return false;
    }
    return true;
  }

  /** Whether a word can start or end before {@code index}: at a sign, a space or "marinaEmail"'s change to a capital. */
  private static boolean edge(String text, int index) {
    if (index <= 0 || index >= text.length())
      return true;
    char before = text.charAt(index - 1);
    char after = text.charAt(index);
    return !Character.isLetterOrDigit(before) || !Character.isLetterOrDigit(after)
      || Character.isLowerCase(before) && Character.isUpperCase(after);
  }

  private String number(Found found) {
    String text = found.group();
    if (found.group(1) != null ? recentDate(text) : digits(text) < LONG_NUMBER || years(text))
      return text;
    if (found.group(1) == null) {
      // "2026 40" in "In 2026 40 million accounts": the year stays, and so does a short number beside it.
      Matcher first = YEAR_FIRST_IN_RUN.matcher(text);
      if (first.matches() && year(first.group(1)) && apart(first.group(2), first.group(3)))
        return first.group(1) + first.group(2) + besideYear(first.group(3));
      Matcher last = YEAR_LAST_IN_RUN.matcher(text);
      if (last.matches() && year(last.group(3)) && digits(last.group(1)) <= 2)
        return last.group(1) + last.group(2) + last.group(3);
    }
    numbers++;
    // A bracket opened just before the number closes after it, outside the match.
    return text.startsWith("(") && !text.contains(")") ? "(" + NUMBER : NUMBER;
  }

  /** Whether a year and the digits beside it are two things, such as "2026 40 million" or a year that ends a line. */
  private static boolean apart(String between, String rest) {
    return digits(rest) <= 2 || between.indexOf('\n') >= 0;
  }

  private String besideYear(String rest) {
    if (digits(rest) < 4)
      return rest;
    numbers++;
    return NUMBER;
  }

  private static long digits(String text) {
    return text.chars().filter(c -> c >= '0' && c <= '9').count();
  }

  /** "2024-2025" or "2024, 2025": nothing but recent years. */
  private boolean years(String run) {
    return YEARS.matcher(run).matches() && Pattern.compile("[^0-9]+").splitAsStream(run).allMatch(this::year);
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
    if (bare.isEmpty() || NO_CODE.contains(bare.toLowerCase(Locale.ROOT))
      || !named && bare.chars().skip(1).allMatch(c -> Character.isLowerCase(c) || c == '-'))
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
    int last = 0, most = 0, row = 0;
    for (int i = 0; i < word.length(); i++) {
      char c = word.charAt(i);
      int kind = Character.isDigit(c) ? 2 : Character.isLetter(c) ? 1 : 0;
      letters |= kind == 1;
      digits |= kind == 2;
      if (kind != 0) {
        if (last != 0 && last != kind)
          turns++;
        last = kind;
        row = kind == 2 ? row + 1 : 0;
        most = Math.max(most, row);
      }
      if (i > 0 && Character.isUpperCase(c) && Character.isLowerCase(word.charAt(i - 1)))
        humps++;
    }
    if (letters && digits)
      // One digit between two words is a name, such as Jet2holidays, and so are words and short numbers with dashes.
      return !DASHED.matcher(word).matches() && (turns >= 3 || turns == 2 && most > 1 || word.length() >= 16);
    return word.length() >= 32 && word.indexOf('-') < 0 || humps >= 4;
  }

  /** The usernames as {@link #plain} writes text and {@link #alike} compares it, the longest first. */
  private static List<String> folded(Collection<String> saved) {
    Set<String> all = new LinkedHashSet<>();
    for (String name : saved) {
      if (name == null)
        continue;
      String folded = alike(plain(name).replace('\n', ' '));
      if (folded.isEmpty())
        continue;
      all.add(folded);
      // "Hello jordy" in a notice to jordy@example.com: the part before the @ is as telling as the address.
      int at = folded.indexOf('@');
      if (at >= LOCAL_PART && !MAILBOXES.contains(folded.substring(0, at)))
        all.add(folded.substring(0, at));
    }
    return all.stream()
      .sorted(Comparator.comparingInt(String::length).reversed().thenComparing(Comparator.naturalOrder())).toList();
  }

  /** Lower case and one form for dashes and apostrophes, one character for each, so positions stay the same. */
  static String alike(String text) {
    char[] folded = text.toCharArray();
    for (int i = 0; i < folded.length; i++) {
      char c = folded[i];
      if (c >= 0x2010 && c <= 0x2015 || c == 0x2212)
        folded[i] = '-';
      else if (c == 0x2018 || c == 0x2019 || c == 0x02bc || c == 0x2032 || c == '`' || c == 0xb4)
        folded[i] = '\'';
      else
        folded[i] = Character.toLowerCase(Character.toUpperCase(c));
    }
    return new String(folded);
  }
}
