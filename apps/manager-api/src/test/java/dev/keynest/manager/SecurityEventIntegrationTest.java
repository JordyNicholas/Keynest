package dev.keynest.manager;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.security.SecurityEventLogger;
import dev.keynest.manager.testing.TestAccounts;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {"keynest.rate-limit.limit=1"})
@AutoConfigureMockMvc
class SecurityEventIntegrationTest {

  private static final Pattern EVENT_ID = Pattern.compile("event_id=(\\S+) ");

  @Autowired
  MockMvc mockMvc;
  @Autowired
  TestAccounts accounts;
  @Autowired
  AuthService auth;
  @Autowired
  JdbcTemplate jdbc;

  @Test
  void capturesAuthenticationAndLimiterRejectionWithoutSensitiveInputs() throws Exception {
    Logger logger = (Logger) LoggerFactory.getLogger(SecurityEventLogger.class);
    var capture = new ListAppender<ILoggingEvent>();
    capture.start();
    logger.addAppender(capture);
    try {
      for (int attempt = 0; attempt < 2; attempt++) {
        mockMvc.perform(post(ApiPaths.AUTH_LOGIN).contentType(MediaType.APPLICATION_JSON)
          .header("Authorization", "Bearer header-secret-sentinel").queryParam("key", "query-secret-sentinel")
          .content("{\"email\":\"email-secret-sentinel@example.invalid\",\"password\":\"password-secret-sentinel\"}")
          .with(request -> {
            request.setRemoteAddr("192.0.2.92");
            return request;
          })).andExpect(attempt == 0 ? status().isUnauthorized() : status().isTooManyRequests());
      }
      assertThat(capture.list).hasSize(2);
      assertThat(capture.list.get(0).getFormattedMessage())
        .contains("action=AUTH_LOGIN outcome=REJECTED http_status=401");
      assertThat(capture.list.get(1).getFormattedMessage())
        .contains("action=AUTH_LOGIN outcome=REJECTED http_status=429");
      for (var event : capture.list) {
        assertThat(event.getFormattedMessage()).doesNotContain("sentinel", "192.0.2.92", "Authorization");
        assertThat(event.getThrowableProxy()).isNull();
      }
    } finally {
      logger.detachAppender(capture);
      capture.stop();
    }
  }

  /** ADR-0027 §7: each event is also a row; a signed-in request names its owner, a sign-in attempt names nobody. */
  @Test
  void rowsMatchTheLogLinesAndNameOnlyTheSignedInOwner() throws Exception {
    String email = "events-owner-sentinel@example.test";
    String password = "MasterPassphrase!42-sentinel";
    String token = accounts.register(email, password).token();
    UUID owner = auth.requireUser("Bearer " + token).getId();
    Logger logger = (Logger) LoggerFactory.getLogger(SecurityEventLogger.class);
    var capture = new ListAppender<ILoggingEvent>();
    capture.start();
    logger.addAppender(capture);
    try {
      mockMvc.perform(
        post(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
          .content("{\"label\":\"label-sentinel\",\"url\":\"https://url-sentinel.example\","
            + "\"username\":\"username-sentinel\",\"generate\":true}"))
        .andExpect(status().isOk());
      mockMvc.perform(get(ApiPaths.VAULT_ITEMS).header("Authorization", "Bearer " + token)).andExpect(status().isOk());
      mockMvc.perform(post(ApiPaths.AUTH_LOGIN).contentType(MediaType.APPLICATION_JSON)
        .content("{\"email\":\"" + email + "\",\"password\":\"wrong-password-sentinel\"}").with(request -> {
          request.setRemoteAddr("192.0.2.93");
          return request;
        })).andExpect(status().isUnauthorized());
      mockMvc.perform(post(ApiPaths.AUTH_LOGIN).contentType(MediaType.APPLICATION_JSON)
        .content("{\"email\":\"" + email + "\",\"password\":\"" + password + "\"}").with(request -> {
          request.setRemoteAddr("192.0.2.94");
          return request;
        })).andExpect(status().isOk());
    } finally {
      logger.detachAppender(capture);
      capture.stop();
    }

    Map<String, UUID> ids = new java.util.LinkedHashMap<>();
    for (var event : capture.list) {
      String line = event.getFormattedMessage();
      Matcher id = EVENT_ID.matcher(line);
      assertThat(id.find()).isTrue();
      ids.put(line.contains("http_status=401") ? "failed" : line.replaceAll(".* action=(\\S+) .*", "$1"),
        UUID.fromString(id.group(1)));
    }
    // Written by the background writer, without asking it to.
    long deadline = System.nanoTime() + java.time.Duration.ofSeconds(10).toNanos();
    while (jdbc.queryForObject("SELECT COUNT(*) FROM security_events WHERE event_id = ?", Long.class,
      ids.get("AUTH_LOGIN")) == 0 && System.nanoTime() < deadline)
      Thread.sleep(50);

    assertThat(row(ids.get("VAULT_CREATE"))).containsEntry("outcome", "SUCCESS").containsEntry("account_id", owner);
    assertThat(row(ids.get("VAULT_LIST"))).containsEntry("outcome", "SUCCESS").containsEntry("account_id", owner);
    Map<String, Object> failed = row(ids.get("failed"));
    assertThat(failed).containsEntry("action", "AUTH_LOGIN").containsEntry("outcome", "REJECTED");
    assertThat(failed.get("account_id")).isNull();
    assertThat(((Number) failed.get("http_status")).intValue()).isEqualTo(401);
    Map<String, Object> signedIn = row(ids.get("AUTH_LOGIN"));
    assertThat(signedIn).containsEntry("outcome", "SUCCESS");
    assertThat(signedIn.get("account_id")).as("a sign-in is not yet a signed-in request").isNull();
    for (Map<String, Object> row : jdbc.queryForList("SELECT * FROM security_events"))
      assertThat(row.toString()).doesNotContain("sentinel", "192.0.2.9", "example.test", "Bearer", token);
  }

  private Map<String, Object> row(UUID eventId) {
    assertThat(eventId).isNotNull();
    return jdbc.queryForMap("SELECT * FROM security_events WHERE event_id = ?", eventId);
  }
}
