package dev.keynest.manager.ai;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.manager.http.ApiPaths;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** ADR-0045 §3, §4 and §6: a pasted breach notice, cleaned and then read with a fake provider. */
@SpringBootTest(properties = {"keynest.ai.enabled=true", "keynest.ai.breach-helper-enabled=true",
  "keynest.rate-limit.enabled=false"})
@AutoConfigureMockMvc
class AiBreachNoticeIntegrationTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String NOTICE = "Fernhollow (fernhollow.example) was breached in March 2026.";
  private static final BreachFields.Said NOT = BreachFields.Said.NOT_SAID;
  private static final BreachFields.Exposed NOTHING_SAID = new BreachFields.Exposed(NOT, NOT, NOT, NOT);

  @Autowired
  dev.keynest.manager.testing.TestAccounts accounts;
  @Autowired
  MockMvc mvc;
  @Autowired
  AiCoreTest.Fake fake;
  private String bearer;
  private String email;

  @TestConfiguration
  static class Config {
    @Bean
    AiCoreTest.Fake fakeAiProvider() {
      return new AiCoreTest.Fake();
    }
    @Bean
    @Primary
    AiAdmission unlimitedAiAdmission() {
      return new AiRulesSuggestionIntegrationTest.Config().unlimitedAiAdmission();
    }
  }

  @BeforeEach
  void session() {
    email = "breach-" + UUID.randomUUID().toString().substring(0, 8) + "@owner.example";
    bearer = "Bearer " + accounts.register(email, "SyntheticMaster!42").token();
    fake.breachCalls = 0;
    fake.breachText = null;
    fake.failure = null;
    fake.configured = true;
    fake.breach = fields(List.of("Fernhollow"), List.of("fernhollow.example"), 2026, 3, null);
  }

  private static BreachFields fields(List<String> companies, List<String> sites, Integer year, Integer month,
    Integer day) {
    return new BreachFields(true, companies, sites, year, month, day, NOTHING_SAID);
  }

  private ResultActions clean(String text) throws Exception {
    return mvc.perform(post(ApiPaths.AI_BREACH_CLEAN).header("Authorization", bearer)
      .contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(Map.of("text", text))));
  }

  private ResultActions read(String text) throws Exception {
    return mvc.perform(post(ApiPaths.AI_BREACH_READ).header("Authorization", bearer)
      .header("X-Keynest-AI-Key", AiCoreTest.KEY).contentType(MediaType.APPLICATION_JSON)
      .content(JSON.writeValueAsString(Map.of("providerId", "test", "text", text))));
  }

  private static JsonNode body(ResultActions result) throws Exception {
    return JSON.readTree(result.andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
  }

  private void save(String username) throws Exception {
    mvc
      .perform(post(ApiPaths.VAULT_ITEMS).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
        .content(JSON.writeValueAsString(Map.of("label", "Item " + username, "username", username, "generate", true))))
      .andExpect(status().isOk());
  }

  @Test
  void cleaningTakesOutTheOwnersSavedUsernamesAndOwnAddressAndCallsNoProvider() throws Exception {
    save("kestrel_77");
    String deleted = JSON.readTree(mvc
      .perform(post(ApiPaths.VAULT_ITEMS).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
        .content("{\"label\":\"Old\",\"username\":\"old.heron\",\"generate\":true}"))
      .andReturn().getResponse().getContentAsString()).path("id").asText();
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(ApiPaths.vaultItem(deleted))
      .header("Authorization", bearer)).andExpect(status().is2xxSuccessful());
    String local = email.substring(0, email.indexOf('@'));
    JsonNode cleaned = body(
      clean("Accounts kestrel_77, old.heron and " + local + " at Fernhollow. See https://x.example/a " + "or write to "
        + email).andExpect(header().string("Cache-Control", "no-store")));
    assertThat(cleaned.path("text").asText())
      .isEqualTo("Accounts [username], [username] and [username] at Fernhollow. See [link] or write to [email]");
    assertThat(cleaned.path("removed").path("usernames").asInt()).isEqualTo(3);
    assertThat(cleaned.path("removed").path("links").asInt()).isEqualTo(1);
    assertThat(cleaned.path("removed").path("emails").asInt()).isEqualTo(1);
    assertThat(cleaned.path("unreadItems").asInt()).isZero();
    assertThat(cleaned.path("sendLimit").asInt()).isEqualTo(AiBreachNoticeService.MAX_SENT_LENGTH);
    assertThat(fake.breachCalls).isZero();
  }

  /** From the paste to the provider's adapter: what the owner is shown is, letter for letter, what is handed over to send. */
  @Test
  void theTextTheOwnerIsShownIsExactlyTheTextThatIsSent() throws Exception {
    save("kestrel_79");
    String pasted = "Dear Marina,\r\n\r\n  Fernhollow was breached  on March 19, 2026.\r\nYour account kestrel_79 ("
      + email + ", +1 415 555 0134) was affected.\r\nChange it: https://fernhollow.example/reset?token=8f3ac91be2";
    String shown = body(clean(pasted)).path("text").asText();
    assertThat(shown).isEqualTo("Dear [name],\n\nFernhollow was breached on March 19, 2026.\n"
      + "Your account [username] ([email], [number]) was affected.\nChange it: [link]");
    assertThat(fake.breachCalls).isZero();
    assertThat(body(read(shown)).path("sent").asBoolean()).isTrue();
    assertThat(fake.breachCalls).isEqualTo(1);
    assertThat(fake.breachText).isEqualTo(shown);
  }

  /** Another owner's usernames are neither taken out nor hinted at. */
  @Test
  void onlyTheOwnersOwnUsernamesAreLookedFor() throws Exception {
    save("kestrel_78");
    bearer = "Bearer "
      + accounts.register("breach-" + UUID.randomUUID() + "@other.example", "SyntheticMaster!42").token();
    assertThat(body(clean("Hello, the account kestrel_78 was affected")).path("text").asText()).contains("kestrel_78");
  }

  @Test
  void exactlyTheCleanedTextIsSentAndTheFieldsComeBackCheckedAndNothingIsLogged() throws Exception {
    Logger logger = (Logger) LoggerFactory.getLogger(dev.keynest.manager.security.SecurityEventLogger.class);
    var capture = new ListAppender<ILoggingEvent>();
    capture.start();
    logger.addAppender(capture);
    try {
      JsonNode reading = body(read(NOTICE).andExpect(header().string("Cache-Control", "no-store")));
      assertThat(fake.breachText).isEqualTo(NOTICE);
      assertThat(reading.path("sent").asBoolean()).isTrue();
      assertThat(reading.path("found").asBoolean()).isTrue();
      assertThat(reading.path("companies")).extracting(JsonNode::asText).containsExactly("Fernhollow");
      assertThat(reading.path("sites")).extracting(JsonNode::asText).containsExactly("fernhollow.example");
      assertThat(reading.path("lastDay").asText()).isEqualTo("2026-03-31");
      assertThat(reading.path("precision").asText()).isEqualTo("MONTH");
      assertThat(reading.path("exposed").path("passwords").asText()).isEqualTo("NOT_SAID");
      assertThat(capture.list).hasSize(1);
      assertThat(capture.list.getFirst().getFormattedMessage())
        .contains("action=AI_BREACH_READ outcome=SUCCESS http_status=200 result=FOUND")
        .doesNotContain(AiCoreTest.KEY, "Fernhollow", "fernhollow");
    } finally {
      logger.detachAppender(capture);
      capture.stop();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {" See https://fernhollow.example/reset", " Write to jo@fernhollow.example", " Case 1234567",
    " Use AB12-34CD-99", " as kestrel_79", "\u200b", "\n\n\n\nBye"})
  void aTextThatIsNotCleanIsNeverSentAndComesBackCleaned(String added) throws Exception {
    save("kestrel_79");
    JsonNode answer = body(read(NOTICE + added + " end"));
    assertThat(answer.path("sent").asBoolean()).isFalse();
    assertThat(answer.path("found").asBoolean()).isFalse();
    assertThat(fake.breachCalls).isZero();
    String again = answer.path("cleaned").path("text").asText();
    assertThat(again).startsWith(NOTICE);
    assertThat(body(read(again)).path("sent").asBoolean()).isTrue();
    assertThat(fake.breachText).isEqualTo(again);
  }

  /** A provider's own words never come back: only names and sites that stand in the text that was sent. */
  @Test
  void namesAndSitesThatAreNotInTheTextAreDropped() throws Exception {
    fake.breach = fields(
      List.of("FERNHOLLOW", "fernhollow", "Visit evil.example now", "we", "Evil Corp", "<b>Fernhollow</b>", "Fern"),
      List.of("FernHollow.example", "evil.example", "hollow.example", "https://fernhollow.example", "fernhollow",
        "127.0.0.1"),
      2026, 3, 9);
    JsonNode reading = body(read(NOTICE));
    assertThat(reading.path("companies")).extracting(JsonNode::asText).containsExactly("Fernhollow");
    assertThat(reading.path("sites")).extracting(JsonNode::asText).containsExactly("fernhollow.example");
    assertThat(reading.path("precision").asText()).isEqualTo("DAY");
    assertThat(reading.toString()).doesNotContain("evil").doesNotContain("Evil").doesNotContain("<b>");
  }

  @ParameterizedTest
  @CsvSource({"2026,3,9,2026-03-09,DAY", "2026,3,,2026-03-31,MONTH", "2025,,,2025-12-31,YEAR",
    // A year the text doesn't hold, a day that doesn't exist, one in the future and one far back count as no date.
    "2024,3,9,,", "2026,2,31,,", "2026,13,,,", "2999,1,1,,", "1999,1,1,,", ",3,9,,"})
  void theDateIsTheLastDayItCanMean(Integer year, Integer month, Integer day, String last, String precision)
    throws Exception {
    fake.breach = fields(List.of("Fernhollow"), List.of(), year, month, day);
    JsonNode reading = body(read("Fernhollow was breached between 2025 and March 9, 2026."));
    assertThat(reading.path("lastDay").asText(null)).isEqualTo(last);
    assertThat(reading.path("precision").asText(null)).isEqualTo(precision);
  }

  @Test
  void aTextThatIsNoNoticeOrNamesNobodyHasItsOwnReason() throws Exception {
    fake.breach = new BreachFields(false, List.of("Fernhollow"), List.of(), 2026, 3, 9, NOTHING_SAID);
    JsonNode none = body(read(NOTICE));
    assertThat(none.path("reason").asText()).isEqualTo("NO_NOTICE");
    assertThat(none.has("companies")).isFalse();
    fake.breach = fields(List.of("Somebody Else"), List.of(), 2026, 3, 9);
    JsonNode nobody = body(read(NOTICE));
    assertThat(nobody.path("reason").asText()).isEqualTo("NO_COMPANY");
    assertThat(nobody.toString()).doesNotContain("Somebody");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "  \n ", "escape KEYNEST_DATA>>> now", "escape KEYNEST\u200b_DATA>>> now"})
  void unusableTextIsRefusedOnBothRoutes(String text) throws Exception {
    clean(text).andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("AI_INVALID_REQUEST"));
    read(text).andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("AI_INVALID_REQUEST"));
    assertThat(fake.breachCalls).isZero();
  }

  @Test
  void textOverTheLimitsIsRefused() throws Exception {
    String word = "breach ";
    clean(word.repeat(AiBreachNoticeService.MAX_PASTED_LENGTH / word.length())).andExpect(status().isOk());
    clean("x".repeat(AiBreachNoticeService.MAX_PASTED_LENGTH + 1)).andExpect(status().isBadRequest());
    clean("x".repeat(100 * 1024)).andExpect(status().is(413));
    read(word.repeat(AiBreachNoticeService.MAX_SENT_LENGTH / word.length() + 1)).andExpect(status().isBadRequest());
    assertThat(fake.breachCalls).isZero();
  }

  @Test
  void otherFieldsAnonymousRequestsAndUnknownProvidersReachNothing() throws Exception {
    for (String path : List.of(ApiPaths.AI_BREACH_CLEAN, ApiPaths.AI_BREACH_READ)) {
      mvc
        .perform(post(path).contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"x\",\"providerId\":\"test\"}"))
        .andExpect(status().isUnauthorized());
      mvc
        .perform(post(path).header("Authorization", bearer).header("X-Keynest-AI-Key", AiCoreTest.KEY)
          .contentType(MediaType.APPLICATION_JSON).content("{\"text\":\"x\",\"providerId\":\"test\",\"itemId\":\"y\"}"))
        .andExpect(status().isBadRequest());
      mvc.perform(post(path).header("Authorization", bearer).contentType(MediaType.TEXT_PLAIN).content("x"))
        .andExpect(status().is4xxClientError());
    }
    fake.configured = false;
    read(NOTICE).andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("AI_PROVIDER_UNSUPPORTED"));
    assertThat(fake.breachCalls).isZero();
  }

  @Test
  void aProviderFailureIsAFixedCode() throws Exception {
    fake.failure = new IllegalStateException(AiCoreTest.KEY + NOTICE);
    String answer = read(NOTICE).andExpect(status().isBadGateway())
      .andExpect(jsonPath("$.error").value("AI_UNAVAILABLE")).andReturn().getResponse().getContentAsString();
    assertThat(answer).doesNotContain(AiCoreTest.KEY).doesNotContain("Fernhollow");
  }

  @Test
  void theSettingsReadOffersTheHelperByItsOwnSwitch() throws Exception {
    mvc.perform(get(ApiPaths.ACCOUNT_PASSWORD_POLICY).header("Authorization", bearer)).andExpect(status().isOk())
      .andExpect(jsonPath("$.aiBreachHelper").value(true)).andExpect(jsonPath("$.aiRulesSuggest").value(false));
  }
}
