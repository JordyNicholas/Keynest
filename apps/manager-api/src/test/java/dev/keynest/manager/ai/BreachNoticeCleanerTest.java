package dev.keynest.manager.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

/** ADR-0045 §3: what is taken out of a pasted breach notice before it can be sent, and what stays readable. */
class BreachNoticeCleanerTest {
  static final LocalDate TODAY = LocalDate.of(2026, 12, 31);

  static BreachNoticeCleaner.Cleaned clean(String text, String... usernames) {
    return BreachNoticeCleaner.clean(text, new SavedUsernames.Names(List.of(usernames), 0), TODAY);
  }

  static Stream<JsonNode> notices() throws Exception {
    Path file = Stream.of("docs", "../../docs").map(docs -> Path.of(docs, "design/ai/breach-helper-texts.json"))
      .filter(Files::exists).findFirst().orElseThrow();
    return StreamSupport.stream(new ObjectMapper().readTree(Files.readAllBytes(file)).path("texts").spliterator(),
      false);
  }

  static String[] strings(JsonNode list) {
    List<String> strings = new ArrayList<>();
    list.forEach(value -> strings.add(value.asText()));
    return strings.toArray(String[]::new);
  }

  static Stream<Arguments> noticeTexts() throws Exception {
    return notices().map(notice -> Arguments.of(notice.path("id").asText(), notice));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("noticeTexts")
  void aWholeNoticeLosesItsPrivateDetailsAndKeepsWhatHappened(String id, JsonNode notice) {
    String cleaned = clean(notice.path("text").asText(), strings(notice.path("usernames"))).text();
    for (String gone : strings(notice.path("gone")))
      assertThat(cleaned).doesNotContainIgnoringCase(gone);
    for (String stay : strings(notice.path("stay")))
      assertThat(cleaned).contains(stay);
    assertThat(cleaned).doesNotContain("://", "@").doesNotContainPattern("\\d{6}");
    // The server sends only a text that cleaning leaves as it is, so the one it gave must be such a text.
    assertThat(clean(cleaned, strings(notice.path("usernames"))).text()).isEqualTo(cleaned);
  }

  @ParameterizedTest
  @ValueSource(strings = {"https://acme.com", "http://acme.com/reset?token=abc", "HTTPS://ACME.COM/x", "www.acme.com",
    "ftp://files.acme.com/a", "acme.com/reset/abc", "acme.com:8443", "acme.com?u=1", "click.news.mail.acme.com",
    "a8f3k2m9.acme.com", "mailto:jo@acme.com", "tel:+15550100", "app-link://open/abc", "https://jo:pw@acme.com/",
    "http\u200bs://acme.com/reset", "ｈｔｔｐｓ://acme.com/x", "https://пример.example/вход"})
  void linksGo(String link) {
    var cleaned = clean("Open " + link + " now");
    assertThat(cleaned.text()).isEqualTo("Open [link] now");
    assertThat(cleaned.removed().links()).isPositive();
  }

  @ParameterizedTest
  @ValueSource(strings = {"acme.com", "shop.acme.com", "acme.co.uk", "Booking.com", "acme.com."})
  void aPlainSiteNameStays(String site) {
    assertThat(clean("Your account at " + site + " was affected").text())
      .isEqualTo("Your account at " + site + " was affected");
  }

  @ParameterizedTest
  @ValueSource(strings = {"jo@acme.com", "jo.b+news@mail.acme.co.uk", "JO@ACME.COM", "jo\u00ad@acme.com",
    "j***o@acme.com", "jo＠acme.com", "jo@localhost"})
  void emailAddressesGo(String address) {
    assertThat(clean("Sent to " + address + " today").text()).isEqualTo("Sent to [email] today");
  }

  @Test
  void savedUsernamesGoWhateverTheirCaseAndLength() {
    assertThat(clean("Account Blue-Jay7 and x9 and JB, not jbx.", "blue-jay7", "x9", "jb").text())
      .isEqualTo("Account [username] and [username] and [username], not jbx.");
    assertThat(clean("Hello there.\nYour login marina was used", "marina@example.net").text())
      .contains("Your login [username] was used");
    // A username made only of letters goes as a whole word, so it can't take ordinary words apart.
    assertThat(clean("email, mailing and mail", "mail").text()).isEqualTo("email, mailing and [username]");
    // One with a digit or a sign goes wherever it stands.
    assertThat(clean("loginjo_77was", "jo_77").text()).isEqualTo("login[username]was");
    // Hidden characters can't split it.
    assertThat(clean("Hi jo\u200b_\u200d77", "jo_77").text()).doesNotContain("77");
  }

  @Test
  void usernamesThatLookLikePlaceholdersLeaveThePlaceholdersWhole() {
    var cleaned = clean("See https://acme.com and jo@acme.com or email", "link", "email", "number");
    assertThat(cleaned.text()).isEqualTo("See [link] and [email] or [username]");
  }

  @ParameterizedTest
  @ValueSource(strings = {"4111111111111111", "4111 1111 1111 1111", "4111-1111-1111-1111", "+1 415 555 0134",
    "(415) 555-0134", "+44 (0)20 7946 0958", "123456", "123 456", "123.456.789-09", "192.168.10.24", "1988-04-03",
    "03/04/1988", "3.4.88", "98765-4321", "20-45-63 12345678", "٤١١١١١١١", "４１１１ １１１１"})
  void longNumbersGo(String number) {
    String cleaned = clean("It is " + number + " here").text();
    assertThat(cleaned).contains("[number]").endsWith(" here").doesNotContainPattern("\\d{3}");
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {"card ending in 4242.|card ending in [number].",
    "SSN XXX-XX-5521|SSN XXX-XX-[number]", "card **** 4242|card **** [number]", "card •••• 4242|card •••• [number]",
    "cartão final 4242|cartão final [number]", "a plan ending in 2026 or later|a plan ending in [number] or later"})
  void theLastDigitsOfACardOrAnIdentityNumberGo(String text, String cleaned) {
    assertThat(clean(text).text()).isEqualTo(cleaned);
  }

  @ParameterizedTest
  @ValueSource(strings = {"March 3, 2026", "3 March 2026", "2026-03-03", "03/03/2026", "3.3.2026", "03/2026", "2026-03",
    "3-Mar-2026", "2025-2026", "between 2024 and 2025", "In 2026 40 million", "12,500 people", "24/7",
    "03/01/2026 - 03/15/2026", "2026-03-03 10:30", "9 to 5", "in 2012"})
  void datesAndShortNumbersStay(String text) {
    assertThat(clean("Seen " + text + " by us").text()).isEqualTo("Seen " + text + " by us");
  }

  @Test
  void anOldYearGoesBecauseItMayBeADateOfBirth() {
    assertThat(clean("born April 3, 1988, member since 2009").text())
      .isEqualTo("born April 3, [number], member since [number]");
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {"Your temporary password: hunterbunny|Your temporary password: [code]",
    "Your password is Winter2024!|Your password is [code]!", "Your PIN: 4821.|Your PIN: [code].",
    "the code is 4821|the code is [code]", "Sua senha: abacaxi|Sua senha: [code]",
    "Your password is safe|Your password is safe", "Your password was exposed|Your password was exposed",
    "Use AB12-34CD-99 now|Use [code] now", "Use k2J9x4Qz now|Use [code] now",
    "Use f47ac10b-58cc-4372-a567-0e02b2c3d479 now|Use [code] now",
    "hashed with PBKDF2-SHA256 and AES-256-GCM|hashed with PBKDF2-SHA256 and AES-256-GCM",
    "23andMe, 1Password and Office365|23andMe, 1Password and Office365",
    "a third-party, 30-day review|a third-party, 30-day review"})
  void codesAndPasswordsGoAndOrdinaryWordsStay(String text, String cleaned) {
    assertThat(clean(text).text()).isEqualTo(cleaned);
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {"Dear Ana Maria de Souza,|Dear [name],", "Hi Jo!|Hi [name]!",
    "Olá, João,|Olá, [name],", "> Hello Jo|> Hello [name]",
    "Hello, we are writing because something happened at Acme.|Hello, we are writing because something happened at Acme."})
  void theNameInAGreetingGoes(String text, String cleaned) {
    assertThat(clean(text).text()).isEqualTo(cleaned);
  }

  /** Whatever the text, a cleaned text stays as it is, and no link, address or long number is left in it. */
  @Test
  void cleaningIsStableForRandomText() {
    String[] pieces = {"jo", "@", ".", "acme.com", "/", "https://", "www.", " ", "\n", "4", "12", "2026", "1988", "-",
      ":", "password", "[", "]", "[link]", "[email", "link]", "é", "\u0301", "\u200b", "ﬁ", "½", "Dear ", ",",
      "code is ", "aB3", "xY9z", "(", ")", "+", "jo_77", "İ", "１２", "#", "\"", "=", "a\u0300", "㎏", "\ud800", "|"};
    Random random = new Random(45);
    for (int round = 0; round < 20_000; round++) {
      StringBuilder text = new StringBuilder();
      for (int i = random.nextInt(14) + 1; i > 0; i--)
        text.append(pieces[random.nextInt(pieces.length)]);
      var cleaned = clean(text.toString(), "jo_77", "jo", "1988", "link");
      assertThat(cleaned).as("no stable text for <%s>", text).isNotNull();
      assertThat(clean(cleaned.text(), "jo_77", "jo", "1988", "link").text()).as("<%s>", text)
        .isEqualTo(cleaned.text());
      assertThat(cleaned.text()).as("<%s>", text).doesNotContain("jo_77").doesNotContainPattern("\\d{6}")
        .doesNotContainPattern("[a-z]{2}://\\S").doesNotContainPattern("[a-z0-9]@[a-z0-9]");
    }
  }

  /** The longest text with many saved usernames, and texts made to send a pattern back and forth. */
  @Test
  @Timeout(20)
  void longTextsTakeABoundedTime() {
    String[] many = new String[3000];
    for (int i = 0; i < many.length; i++)
      many[i] = "synthetic-user-" + i;
    clean("The quick brown fox was affected by a breach. ".repeat(650), many);
    for (String unit : List.of("a", "1", "a.", "1 ", "1.", "a-", "(", "@", "a@", "https:", "Hi a ", "password:", "[",
      "www.", "1-", "aB", "\n", "a1"))
      clean(unit.repeat(30_000 / unit.length()), "a", "1");
  }
}
