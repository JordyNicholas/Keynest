package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.runtoken.RunTokens;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;

/**
 * ADR-0043 §6: making, refusing, using, listing and revoking a run token leaves nothing secret in the log, even with
 * Keynest, Spring web and Spring JDBC at TRACE.
 */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.second-factor.setup-enabled=true",
  "keynest.browser-session.enabled=true", "keynest.browser-session.origin=https://keynest.example",
  "keynest.run-tokens.enabled=true",
  "spring.datasource.url=jdbc:h2:mem:run-token-trace;MODE=PostgreSQL;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc
class RunTokenTraceHttpIntegrationTest extends RunTokenHttpSupport {
  private static final List<String> RAISED = List.of("dev.keynest", "org.springframework.web",
    "org.springframework.http", "org.springframework.jdbc", "org.springframework.security",
    "org.springframework.web.servlet.mvc.method.annotation", "org.springframework.web.method");

  @Test
  void aTokensWholeLifeLeavesNothingInTheLog() throws Exception {
    Owner owner = enabledOwner();
    Signed browser = browserSignIn(owner);
    String name = "Canary " + UUID.randomUUID();
    String variable = "CANARY_" + UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT);
    UUID item = item(browser, "Deploy", SECRET, null);
    var root = (Logger) LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
    var captured = new ListAppender<ILoggingEvent>();
    captured.start();
    Map<String, Level> before = new HashMap<>();
    for (String raised : RAISED) {
      var logger = (Logger) LoggerFactory.getLogger(raised);
      before.put(raised, logger.getLevel());
      logger.setLevel(Level.TRACE);
    }
    root.addAppender(captured);
    String token;
    String code = nextCode(owner);
    try {
      var wrong = make(browser, wanted(variable, item).put("name", name).put("code", wrongCode(owner)));
      assertThat(wrong.getStatus()).isEqualTo(403);
      assertThat(make(browser, wanted(variable + "-", item).put("name", name).put("code", code)).getStatus())
        .isEqualTo(400);
      Made made = made(browser, wanted(variable, item).put("name", name).put("code", code));
      token = made.token();
      assertThat(run(token).getContentAsString()).contains(SECRET, name, variable);
      assertThat(tokens(browser).toString()).contains(name, variable);
      assertThat(send(browserPost(revoke(made.id()), browser, json())).getStatus()).isEqualTo(200);
      assertThat(run(token).getStatus()).isEqualTo(401);
    } finally {
      root.detachAppender(captured);
      before.forEach((raised, level) -> ((Logger) LoggerFactory.getLogger(raised)).setLevel(level));
    }
    var lines = List.copyOf(captured.list).stream().map(ILoggingEvent::getFormattedMessage).toList();
    assertThat(lines).as("the loggers are on").anyMatch(line -> line.contains("RedactedBody[redacted]"))
      .anyMatch(line -> line.contains("INSERT INTO run_tokens"));
    // Spring JDBC prints each value it binds itself after the statement it belongs to; the token's store binds its own.
    String statement = "";
    for (String line : lines) {
      if (line.contains("Executing prepared SQL statement"))
        statement = line;
      if (line.startsWith("Setting SQL statement parameter value"))
        assertThat(statement).doesNotContain("run_tokens");
    }
    assertThat(lines).as("other stores still print theirs")
      .anyMatch(line -> line.startsWith("Setting SQL statement parameter value"));
    String digest = HexFormat.of().formatHex(RunTokens.digestOf(token).orElseThrow());
    for (String secret : List.of(token, token.substring(RunTokens.PREFIX.length()), digest, name, variable, SECRET,
      PASSWORD))
      assertThat(lines.stream().filter(line -> line.contains(secret)).count()).as("canary in the log").isZero();
  }
}
