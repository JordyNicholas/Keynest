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
    "http\u200bs://acme.com/reset", "acme[.]com/reset/abc", "acme.com;jsessionid=abc", "10.1.2.3/reset/abc",
    "localhost:8080/reset/abc", "intranet:8080/reset/abc", "acme.com\n/reset/abc",
    "https://acme.com/reset?uid=77&token=abcdefghij\nklmnopqrst&next=home/x", "https&#58;//acme.com/a",
    "https://acme.com/reset?t=abcdefgh\nijklmnopqrstuvwxyzabcd\n", "my_mail.acme.com/reset?token=abc",
    "ｈｔｔｐｓ://acme.com/x", "https://пример.example/вход"})
  void linksGo(String link) {
    var cleaned = clean("Open " + link + " now");
    assertThat(cleaned.text().replace('\n', ' ')).isEqualTo("Open [link] now");
    assertThat(cleaned.removed().links()).isPositive();
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {"-acme.com/reset/abc|-[link]", "_acme.com/reset/abc_|_[link]",
    "...acme.com/reset/abc|...[link]"})
  void aSignBeforeALinkDoesntHideIt(String text, String cleaned) {
    assertThat(clean(text).text()).isEqualTo(cleaned);
  }

  @ParameterizedTest
  @ValueSource(strings = {"acme.com", "shop.acme.com", "acme.co.uk", "Booking.com", "acme.com."})
  void aPlainSiteNameStays(String site) {
    assertThat(clean("Your account at " + site + " was affected").text())
      .isEqualTo("Your account at " + site + " was affected");
  }

  @ParameterizedTest
  @ValueSource(strings = {"jo@acme.com", "jo.b+news@mail.acme.co.uk", "JO@ACME.COM", "jo\u00ad@acme.com",
    "j***o@acme.com", "jo＠acme.com", "jo@localhost", "jo@\nacme.com", "jo\n@acme.com", "jo @ acme.com",
    "jo at acme dot com", "jo (at) acme.com", "jo [at] acme [dot] com", "jo&#64;acme.com", "jo&#x40;acme&period;com",
    "jo&amp;#64;acme.com", "jo<wbr>@acme.com", "jo<span class=\"x\">@</span>acme.com", "jo@\n> acme.com",
    "<a href=\"https://acme.com/a\">jo@acme.com</a>"})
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

  /** As mail programs and web pages break, dress up and run together what they show. */
  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {"blue-jay7|blue-~jay7", "blue-jay7|blue~-jay7", "blue-jay7|blue\u2011jay7",
    "blue-jay7|blue\u2013jay7", "blue-jay7|BLUE - JAY7", "john smith99|John~Smith99", "john smith99|johnsmith99",
    "jordy_nicholas|jordy_~nicholas", "jordynicholas|jordy~nicholas", "o'brien|o\u2019brien", "o\u2019brien|O'Brien",
    "marina|marina", "jo 77|jo~77", "jo\u00e3osilva|jo&atilde;osilva", "jo_77|jo&shy;_77",
    "jordy_nicholas|jordy_~> nicholas", "jo_77|jo<b>_77</b>"})
  void aSavedUsernameGoesHoweverItIsWritten(String username, String written) {
    assertThat(clean("It is " + written.replace('~', '\n') + " here", username).text()).startsWith("It is [username]")
      .endsWith("here").doesNotContainIgnoringCase("jo");
  }

  @Test
  void aUsernameRunTogetherWithACapitalGoes() {
    assertThat(clean("Username:marinaEmail:none", "marina").text()).isEqualTo("Username:[username]Email:none");
    assertThat(clean("Userjordynicholasname", "jordynicholas").text()).isEqualTo("User[username]name");
    // Two words that only together spell a username aren't one.
    assertThat(clean("They went on line", "online").text()).isEqualTo("They went on line");
  }

  @Test
  void usernamesThatLookLikePlaceholdersLeaveThePlaceholdersWhole() {
    var cleaned = clean("See https://acme.com and jo@acme.com or email", "link", "email", "number");
    assertThat(cleaned.text()).isEqualTo("See [link] and [email] or [username]");
  }

  @ParameterizedTest
  @ValueSource(strings = {"4111111111111111", "4111 1111 1111 1111", "4111-1111-1111-1111", "+1 415 555 0134",
    "(415) 555-0134", "+44 (0)20 7946 0958", "123456", "123 456", "123.456.789-09", "192.168.10.24", "1988-04-03",
    "03/04/1988", "3.4.88", "98765-4321", "20-45-63 12345678", "٤١١١١١١١", "４１１１ １１１１", "4111\n1111\n1111\n1111",
    "(415) 555-\n0134", "(415)\n555-0134", "4111|1111|1111|1111", "4111:1111:1111:1111", "4111_1111_1111_1111",
    "4111\u00b71111\u00b71111", "4111~1111~1111", "4111\u22121111", "4111, 1111, 1111, 1111", "4111;1111;1111",
    "4111'1111'1111", "4111=1111=1111", "555 2015", "2024 981", "<b>4111</b> <b>1111</b>", "***.456.789-**",
    "4111<wbr>1111", "4111\n> 1111\n> 1111"})
  void longNumbersGo(String number) {
    String cleaned = clean("It is " + number + " here").text();
    assertThat(cleaned).contains("[number]").endsWith(" here").doesNotContainPattern("\\d{3}");
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {"card ending in 4242.|card ending in [number].",
    "SSN XXX-XX-5521|SSN XXX-XX-[number]", "card **** 4242|card **** [number]", "card •••• 4242|card •••• [number]",
    "cartão final 4242|cartão final [number]", "a plan ending in 2026 or later|a plan ending in 2026 or later",
    "card **** 2024|card **** [number]", "card ending in 4242 03/19/2026|card ending in [number] 03/19/2026",
    "SSN XXX-XX-5521 2 accounts|SSN XXX-XX-[number] 2 accounts",
    "began on 01/02/2026 and ended 03/19/2026.|began on 01/02/2026 and ended 03/19/2026.",
    "an access ending 19 March 2026|an access ending 19 March 2026", "ending 03/19/2026|ending 03/19/2026",
    "terminado em 19/03/2026|terminado em 19/03/2026", "* 2026-03-01: first access|* 2026-03-01: first access",
    "\u2022 19 March 2026: letters|\u2022 19 March 2026: letters", "\u2022 12,500 customers|\u2022 12,500 customers",
    "**2026-03-19** we found|**2026-03-19** we found", "**2026** was|**2026** was", "## 12,500 people|## 12,500 people",
    "card ...4242|card ...[number]", "last four digits 4242|last four digits [number]",
    "ending: 4242|ending: [number]"})
  void theLastDigitsOfACardOrAnIdentityNumberGo(String text, String cleaned) {
    assertThat(clean(text).text()).isEqualTo(cleaned);
  }

  @ParameterizedTest
  @CsvSource(delimiter = '/', value = {"> https:||acme.com|f|AbCdEfGhIjKl~> MnOpQrSt~~|AAAA|Rg?u=JoSilva/[link]",
    "https:||acme.com|incident~19|03|2026 - we found it/[link]~19|03|2026 - we found it",
    "https:||acme.com|incident~2026-03-19/[link]~2026-03-19", "Date:03|19|2026/Date:03|19|2026",
    "Data do incidente:19|03|2026/Data do incidente:19|03|2026"})
  void aDateBesideALinkOrAColonStays(String text, String cleaned) {
    assertThat(clean(text.replace("~~", "\u0001").replace('~', '\n').replace("\u0001", "~~").replace('|', '/')).text())
      .isEqualTo(cleaned.replace('~', '\n').replace('|', '/'));
  }

  @Test
  void theStartOfAnAddressThatNamesAMailboxStays() {
    assertThat(clean("Contact support about your account", "support@jo.example", "account@jo.example").text())
      .isEqualTo("Contact support about your account");
  }

  @ParameterizedTest
  @ValueSource(strings = {"March 3, 2026", "3 March 2026", "2026-03-03", "03/03/2026", "3.3.2026", "03/2026", "2026-03",
    "3-Mar-2026", "2025-2026", "between 2024 and 2025", "In 2026 40 million", "12,500 people", "24/7",
    "03/01/2026 - 03/15/2026", "2026-03-03 10:30", "9 to 5", "in 2012"})
  void datesAndShortNumbersStay(String text) {
    assertThat(clean("Seen " + text + " by us").text()).isEqualTo("Seen " + text + " by us");
  }

  @ParameterizedTest
  @CsvSource(delimiter = '/', value = {"phone 2012 3456/phone [number]", "ref 2024 12345/ref [number]",
    "ref 12345 2024/ref [number]", "In 2026 40 million/In 2026 40 million",
    "in 2024, 2025 and 2026/in 2024, 2025 and 2026", "May 30, 2026/May 30, 2026",
    "on March 3, 2026~1-800-555-0188/on March 3, 2026~[number]", "in 2026~120 Harbor Street/in 2026~120 Harbor Street",
    "ref 2024 123456/ref [number]"})
  void aYearBesideADifferentNumberStaysAlone(String text, String cleaned) {
    assertThat(clean(text.replace('~', '\n')).text()).isEqualTo(cleaned.replace('~', '\n'));
  }

  /** Losing only the last day would make an exposed password look changed since. */
  @ParameterizedTest
  @ValueSource(strings = {"On March 19, 2026, 350 customers were affected.", "In March 2026, 150,~~ accounts",
    "ended on March 19, 2026. 350 customers", "Em 19 de mar\u00e7o de 2026, 350 clientes",
    "19 de mayo de 2026 120 personas", "03/01/2026 03/19/2026", "03/01/26 03/19/26",
    "By 03/19/2026 12500 accounts were read", "2026-03-01 2026-03-19",
    "1. 03/01/2026 first access\n2. 03/19/2026 access ended", "1) 2026-03-01 first\n2) 2026-03-19 last",
    "ended at 23:59 03/19/2026", "on September 3rd, 2026\n500 Main Street",
    "2026-03-01T04:10:00Z to 2026-03-19T23:59:00Z"})
  void aDateStaysWhateverNumberStandsBesideIt(String text) {
    String kept = text.replace("150,~~", "150");
    assertThat(clean(kept).text()).isEqualTo(kept);
  }

  @Test
  void aTableKeepsItsDates() {
    assertThat(clean("<tr><td>03/01/2026</td><td>03/19/2026</td></tr>").text()).isEqualTo("03/01/2026 03/19/2026");
    assertThat(clean("\u2022 March 24, 2026 \u2013 12,500 customers told, 4111 1111 1111 on May 3, 1988").text())
      .isEqualTo("\u2022 March 24, 2026 \u2013 12,500 customers told, [number] on May 3, [number]");
  }

  @Test
  void anOldYearGoesBecauseItMayBeADateOfBirth() {
    assertThat(clean("born April 3, 1988, member since 2009").text())
      .isEqualTo("born April 3, [number], member since [number]");
  }

  @Test
  void aPasswordUnderItsNameGoes() {
    assertThat(clean("Your temporary password:\n\nhunterbunny\n\nBye").text())
      .isEqualTo("Your temporary password:\n\n[code]\n\nBye");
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
    "a third-party, 30-day review|a third-party, 30-day review",
    "Jet2holidays and Log4Shell, COVID-19-related|Jet2holidays and Log4Shell, COVID-19-related",
    "Password: not affected|Password: not affected", "Senha: n\u00e3o exposta|Senha: n\u00e3o exposta"})
  void codesAndPasswordsGoAndOrdinaryWordsStay(String text, String cleaned) {
    assertThat(clean(text).text()).isEqualTo(cleaned);
  }

  @ParameterizedTest
  @CsvSource(delimiter = '|', value = {"Dear Ana Maria de Souza,|Dear [name],", "Hi Jo!|Hi [name]!",
    "Olá, João,|Olá, [name],", "> Hello Jo|Hello [name]", "Prezado(a) Jo Silva,|Prezado(a) [name],",
    "Prezada Jo Ana Carolina de Souza Lima,|Prezada [name],",
    "Hello, we are writing to you from Acme today.|Hello, we are writing to you from Acme today.",
    "Hello, Acme was breached in March 2026.|Hello, Acme was breached in March 2026.",
    "Ol\u00e1, a Acme sofreu um vazamento em 19/03/2026.|Ol\u00e1, a Acme sofreu um vazamento em 19/03/2026.",
    "Hello from the Acme security team,|Hello from the Acme security team,", "OL\u00c1 JO\u00c3O,|OL\u00c1 [name],",
    "Bom dia, Jo,|Bom dia, [name],", "Good morning Jo,|Good morning [name],",
    "Dear Mr. and Mrs. Jo P. Smith,|Dear [name],", "<p>Dear Jo,</p>|Dear [name],",
    "Dear Acme customer,|Dear Acme customer,", "Hi there,|Hi there,",
    "Hello, we are writing because something happened at Acme.|Hello, we are writing because something happened at Acme."})
  void theNameInAGreetingGoes(String text, String cleaned) {
    assertThat(clean(text).text()).isEqualTo(cleaned);
  }

  /** Whatever the text, a cleaned text stays as it is, and no link, address or long number is left in it. */
  @Test
  void cleaningIsStableForRandomText() {
    String[] pieces = {"jo", "@", ".", "acme.com", "/", "https://", "www.", " ", "\n", "4", "12", "2026", "1988", "-",
      ":", "password", "[", "]", "[link]", "[email", "link]", "é", "\u0301", "\u200b", "ﬁ", "½", "Dear ", ",",
      "code is ", "aB3", "xY9z", "(", ")", "+", "jo_77", "İ", "１２", "#", "\"", "=", "a\u0300", "㎏", "\ud800", "|",
      "(at)", "[dot]", "&#64;", " at ", " dot ", "~", "_", "\u2011", "ending in ", "last four ", "...", "<b>", "<br>",
      "<", ">", "&atilde;", "\n> ", "; ", "'"};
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
      "www.", "1-", "aB", "\n", "a1", "1\n", "2.1.3 ", "03/03/2026 ", "4242-", "2026 ", "a\n@", "a.b/\n", "1|", "x.",
      "www.a\n", "a at b ", "&amp;", "a dot ", "1.1.1.1", "[dot]", "a_", "2026, ", "2026-", ">", "> ", "<b>", "ab-",
      "<a ", "4111;", "Dear a. b ")) {
      String text = unit.repeat(30_000 / unit.length());
      clean(text, "a", "1");
      // Without usernames, which would take the digits out before the number rules see them.
      clean(text);
    }
    // Every saved username in one text, and one that is found everywhere.
    String[] all = new String[7_500];
    for (int i = 0; i < all.length; i++)
      all[i] = Integer.toString(i, 36);
    clean(String.join(" ", all), all);
  }
}
