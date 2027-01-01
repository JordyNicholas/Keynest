package dev.keynest.manager.ai;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.keynest.manager.config.AiProperties;
import java.time.Clock;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/**
 * ADR-0045: reads a pasted breach notice. {@link #clean} takes private details out and gives the text back for the owner
 * to read; {@link #read} sends exactly such a text and nothing else. What comes back from the provider is checked
 * against the text that was sent, and the owner confirms it before Keynest looks for logins, which is a separate
 * request that involves no AI. Nothing is stored.
 */
@Service
public class AiBreachNoticeService {
  /** The most characters an owner can paste; long notices hold pages of legal text. */
  public static final int MAX_PASTED_LENGTH = 30_000;
  /** The most characters sent to a provider; the owner shortens a longer text. */
  public static final int MAX_SENT_LENGTH = 12_000;
  private static final Pattern HOST = Pattern
    .compile("(?:[\\p{L}\\p{N}](?:[\\p{L}\\p{N}-]{0,61}[\\p{L}\\p{N}])?\\.){1,9}\\p{L}{2,24}");
  private static final Pattern NAME = Pattern.compile("[\\p{L}\\p{N}][\\p{L}\\p{N} &.,'\\u2019+!/-]{0,99}");
  /** Words a provider may give for a company that name none. */
  private static final Set<String> NO_NAME = Set.of("we", "us", "our", "you", "your", "company", "the company",
    "our company", "service", "link", "email", "username", "number", "code", "name");

  private final AiProperties properties;
  private final Map<String, AiProvider> providers;
  private final AiProviderCalls calls;
  private final SavedUsernames usernames;
  private final Clock clock;

  public AiBreachNoticeService(AiProperties properties, List<AiProvider> providers, AiProviderCalls calls,
    SavedUsernames usernames, Clock clock) {
    this.properties = properties;
    this.providers = providers.stream().collect(Collectors.toUnmodifiableMap(AiProvider::id, Function.identity()));
    this.calls = calls;
    this.usernames = usernames;
    this.clock = clock;
  }

  public void requireEnabled() {
    if (!properties.breachHelperOffered())
      throw new AiFailure(AiFailure.Code.AI_DISABLED);
  }

  /** The notice with private details taken out, for the owner to read. Reaches no provider. */
  public Prepared clean(UUID owner, String pasted) {
    requireEnabled();
    requirePlain(pasted, MAX_PASTED_LENGTH);
    return prepared(pasted, usernames.of(owner));
  }

  /**
   * Sends {@code text} when it is a cleaned text, as the owner last saw it. Otherwise, such as after an edit that brought
   * a link back, nothing is sent and the answer holds the text cleaned again.
   */
  public Reading read(UUID owner, String providerId, String text, AiKeySource key) {
    requireEnabled();
    AiProvider provider = providers.get(providerId);
    if (provider == null || !provider.configured())
      throw new AiFailure(AiFailure.Code.AI_PROVIDER_UNSUPPORTED);
    requirePlain(text, MAX_SENT_LENGTH);
    Prepared again = prepared(text, usernames.of(owner));
    if (!again.text().equals(text))
      return Reading.notSent(again);
    BreachFields fields = calls.call(owner, provider, key, credential -> provider.readBreachNotice(text, credential));
    if (fields == null || !fields.notice())
      return Reading.nothing("NO_NOTICE");
    List<String> sites = sites(fields.sites(), text);
    List<String> companies = companies(fields.companies(), text);
    if (sites.isEmpty() && companies.isEmpty())
      return Reading.nothing("NO_COMPANY");
    LocalDate today = LocalDate.now(clock.withZone(ZoneOffset.UTC));
    LastDay last = lastDay(fields, text, today);
    return new Reading(true, null, true, null, sites, companies, last.day(), last.precision(), fields.exposed());
  }

  private Prepared prepared(String text, SavedUsernames.Names names) {
    LocalDate today = LocalDate.now(clock.withZone(ZoneOffset.UTC));
    BreachNoticeCleaner.Cleaned cleaned = BreachNoticeCleaner.clean(text, names, today);
    if (cleaned == null || cleaned.text().isBlank())
      throw new AiFailure(AiFailure.Code.AI_INVALID_REQUEST);
    return new Prepared(cleaned.text(), cleaned.removed(), names.unread(), MAX_SENT_LENGTH);
  }

  /** Text, not blank and within {@code limit}, without the marker of the adapters' data block. */
  private static void requirePlain(String text, int limit) {
    if (text == null || text.isBlank() || text.length() > limit
      || BreachNoticeCleaner.plain(text).contains(AiRulesSuggestionService.DELIMITER))
      throw new AiFailure(AiFailure.Code.AI_INVALID_REQUEST);
  }

  /** The provider's site names that are well formed and stand in the text on their own, in lower case. */
  static List<String> sites(List<String> named, String text) {
    List<String> kept = new ArrayList<>();
    for (String site : named) {
      String host = site.strip().toLowerCase(Locale.ROOT);
      if (HOST.matcher(host).matches() && !kept.contains(host) && standsIn(text, host, "\\p{L}\\p{N}_.@-") != null)
        kept.add(host);
    }
    return List.copyOf(kept);
  }

  /** The provider's company names that stand in the text, as the text itself writes them. */
  static List<String> companies(List<String> named, String text) {
    Map<String, String> kept = new LinkedHashMap<>();
    for (String name : named) {
      String asked = name.strip().replaceAll("\\s+", " ");
      String folded = asked.toLowerCase(Locale.ROOT);
      if (asked.length() < 2 || !NAME.matcher(asked).matches() || NO_NAME.contains(folded)
        || asked.codePoints().noneMatch(Character::isLetter))
        continue;
      String written = standsIn(text, asked, "\\p{L}\\p{N}");
      if (written != null)
        kept.putIfAbsent(folded, written.replaceAll("\\s+", " "));
    }
    return List.copyOf(kept.values());
  }

  /**
   * The first place where {@code words} stand in the text, whatever the case and the line breaks between them, with no
   * character of {@code joined} right before or after; {@code null} when there is none.
   */
  private static String standsIn(String text, String words, String joined) {
    String pattern = java.util.Arrays.stream(words.split(" ")).map(Pattern::quote).collect(Collectors.joining("\\s+"));
    // A site name may end a sentence, so a full stop after it is fine unless more of a name follows.
    var found = Pattern
      .compile("(?<![" + joined + "])" + pattern + "(?![" + joined.replace(".", "") + "])(?!\\.[\\p{L}\\p{N}])",
        Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE)
      .matcher(text);
    return found.find() ? found.group() : null;
  }

  /** The day a check starts from, and how much of it the notice gave: {@code DAY}, {@code MONTH} or {@code YEAR}. */
  private record LastDay(LocalDate day, String precision) {
    static final LastDay NONE = new LastDay(null, null);
  }

  /**
   * The last day the notice's date can mean: the end of the month or the year when it gives no more, never after today.
   * A year that doesn't stand in the text is the provider's own, so it counts as no date.
   */
  private static LastDay lastDay(BreachFields fields, String text, LocalDate today) {
    Integer year = fields.year();
    if (year == null || year < today.getYear() - BreachNoticeCleaner.YEARS_BACK || year > today.getYear()
      || !yearStandsIn(year, text))
      return LastDay.NONE;
    try {
      LocalDate last;
      String precision;
      if (fields.month() == null) {
        last = LocalDate.of(year, 12, 31);
        precision = "YEAR";
      } else if (fields.day() == null) {
        last = YearMonth.of(year, fields.month()).atEndOfMonth();
        precision = "MONTH";
      } else {
        last = LocalDate.of(year, fields.month(), fields.day());
        precision = "DAY";
      }
      if (!last.isAfter(today))
        return new LastDay(last, precision);
      // "In 2026" can end today at the latest; a whole date in the future is a mistake.
      return precision.equals("DAY") ? LastDay.NONE : new LastDay(today, precision);
    } catch (DateTimeException notADay) {
      return LastDay.NONE;
    }
  }

  private static boolean yearStandsIn(int year, String text) {
    return Pattern.compile("(?<!\\d)" + year + "(?!\\d)|\\d{1,2}[./-]" + String.format("%02d", year % 100) + "(?!\\d)")
      .matcher(text).find();
  }

  /** How many details of each kind were taken out; never the details. */
  public record Removed(int links, int emails, int usernames, int numbers, int codes, int names) {
  }

  /**
   * The cleaned text.
   *
   * @param removed     how many of each kind were taken out
   * @param unreadItems items whose details Keynest can't open, so their usernames may still be in the text
   * @param sendLimit   the longest text that can be sent
   */
  public record Prepared(String text, Removed removed, int unreadItems, int sendLimit) {
    /** Debug logging prints no text (T11). */
    @Override
    public String toString() {
      return "Prepared[redacted]";
    }
  }

  /**
   * What the notice says, for the owner to check.
   *
   * @param sent      false when the text wasn't clean: nothing went out and {@code cleaned} holds it cleaned again
   * @param found     whether it is a breach notice that names a company or a site
   * @param reason    why nothing was found: {@code NO_NOTICE} or {@code NO_COMPANY}
   * @param sites     site names that stand in the text
   * @param companies company names as the text writes them
   * @param lastDay   the last day the data could have been taken, or {@code null}
   * @param precision how much of that day the notice gives: {@code DAY}, {@code MONTH} or {@code YEAR}
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Reading(boolean sent, Prepared cleaned, boolean found, String reason, List<String> sites,
    List<String> companies, LocalDate lastDay, String precision, BreachFields.Exposed exposed) {
    public Reading {
      sites = sites == null ? null : List.copyOf(sites);
      companies = companies == null ? null : List.copyOf(companies);
    }

    static Reading notSent(Prepared cleaned) {
      return new Reading(false, cleaned, false, null, null, null, null, null, null);
    }

    static Reading nothing(String reason) {
      return new Reading(true, null, false, reason, null, null, null, null, null);
    }

    /** The fixed result the security event carries. */
    String result() {
      return found ? "FOUND" : "NOT_USABLE";
    }

    /** Debug logging prints nothing from the text (T11). */
    @Override
    public String toString() {
      return "Reading[sent=" + sent + ", found=" + found + "]";
    }
  }
}
