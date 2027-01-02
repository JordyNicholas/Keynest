package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;

import dev.keynest.manager.security.SecurityEventStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

/**
 * ADR-0047 §8 with ADR-0033 §5: every case of a run again with the body-logging loggers at TRACE. No start code, session, helper's
 * or task's name, command, variable name, password, login or released secret may reach a log line or a stored security event.
 */
@ExtendWith(OutputCaptureExtension.class)
@DirtiesContext
@TestPropertySource(properties = {
  "spring.datasource.url=jdbc:h2:mem:agent-run-release-logging;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
  "logging.level.dev.keynest=TRACE", "logging.level.org.springframework.security=TRACE",
  "logging.level.org.springframework.web=TRACE", "logging.level.org.springframework.http=TRACE",
  "logging.level.org.springframework.web.servlet.mvc.method.annotation=TRACE",
  "logging.level.org.springframework.web.method=TRACE", "logging.level.org.springframework.jdbc=TRACE",
  "keynest.logging.allow-debug=true"})
class AgentRunReleaseLoggingTest extends AgentRunHttpContract {
  private static final List<String> RAISED = List.of("dev.keynest", "org.springframework.security",
    "org.springframework.web", "org.springframework.http", "org.springframework.web.servlet.mvc.method.annotation",
    "org.springframework.web.method", "org.springframework.jdbc");

  @Autowired
  SecurityEventStore events;

  @AfterEach
  void nothingPrivateReachedTheLogOrAnEvent(CapturedOutput output) {
    events.flush();
    String stored = jdbc.queryForList("SELECT * FROM security_events").toString();
    String logs = output.getAll();
    assertThat(logs.contains("TRACE")).as("TRACE logging ran").isTrue();
    List<String> secrets = new ArrayList<>(ISSUED);
    for (String issued : ISSUED)
      secrets.add(digest(issued));
    secrets
      .addAll(List.of(HELPER_NAME, PROGRAM, "canary-4f1c", ARGUMENT, TASK_NAME, VARIABLE, PASSWORD, SECRET, TOKEN));
    // At TRACE the Vault's own answers print an item's title; nothing of agent runs may.
    assertThat(logs.lines().filter(line -> line.contains(TITLE) && !line.contains("VaultItem")).count())
      .as("a login's title in a log line").isZero();
    assertThat(stored).doesNotContain(TITLE);
    for (String secret : secrets.stream().flatMap(one -> Arrays.stream(AgentToolsHttpContract.disguises(one)))
      .distinct().toList()) {
      // Never print the text that holds a leaked value: say only where it was.
      assertThat(logs.lines().filter(line -> line.contains(secret))
        .map(line -> line.substring(0, Math.min(line.indexOf(secret), 160))).findFirst())
        .as("something private in a log line").isEmpty();
      assertThat(stored.contains(secret)).as("something private in a security event").isFalse();
    }
  }

  /** As its row holds it. */
  private static String digest(String issued) {
    try {
      return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
        .digest(issued.getBytes(java.nio.charset.StandardCharsets.US_ASCII)));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }

  @AfterAll
  static void restoreTheSharedLogLevels() {
    var logging = LoggingSystem.get(AgentRunReleaseLoggingTest.class.getClassLoader());
    for (String name : RAISED)
      logging.setLogLevel(name, null);
    logging.setLogLevel("org.springframework.web.servlet.mvc.method.annotation", LogLevel.INFO);
    logging.setLogLevel("org.springframework.web.method", LogLevel.INFO);
  }
}
