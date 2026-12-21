package dev.keynest.manager.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggerConfiguration;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.mock.env.MockEnvironment;

class DebugLoggingGuardTest {
  @Test
  void startsAtInfoAndWithOtherLibrariesAtDebug() {
    var logging = new Levels().set("org.hibernate", LogLevel.DEBUG).set("com.zaxxer.hikari", LogLevel.TRACE);
    assertThatCode(() -> new DebugLoggingGuard(new MockEnvironment(), logging)).doesNotThrowAnyException();
  }

  @Test
  void refusesDebugOnTheRootKeynestSpringSecurityOrSpringWeb() {
    for (String name : List.of(LoggingSystem.ROOT_LOGGER_NAME, "dev.keynest", "dev.keynest.manager.vault",
      "org.springframework.security", "org.springframework.security.web.FilterChainProxy", "org.springframework.web",
      "org.springframework.web.servlet.DispatcherServlet", "org.springframework.http", "org.apache.coyote.http11",
      "org.apache.tomcat", "org.apache.catalina.core"))
      for (LogLevel level : List.of(LogLevel.DEBUG, LogLevel.TRACE)) {
        var logging = new Levels().set(name, level);
        assertThatThrownBy(() -> new DebugLoggingGuard(new MockEnvironment(), logging)).as(name + " at " + level)
          .isInstanceOf(IllegalStateException.class).hasMessageContaining(name)
          .hasMessageContaining("KEYNEST_LOGGING_ALLOW_DEBUG=true");
      }
  }

  @Test
  void aParentSetToDebugCountsForTheGuardedLoggersBelowIt() {
    var logging = new Levels().set("org.springframework", LogLevel.DEBUG);
    assertThatThrownBy(() -> new DebugLoggingGuard(new MockEnvironment(), logging))
      .hasMessageContaining("org.springframework.security").hasMessageContaining("org.springframework.web");
  }

  @Test
  void refusesSpringRequestDetailLogging() {
    for (String detail : DebugLoggingGuard.REQUEST_DETAILS)
      assertThatThrownBy(() -> new DebugLoggingGuard(new MockEnvironment().withProperty(detail, "true"), new Levels()))
        .hasMessageContaining(detail);
  }

  @Test
  void theOperatorOverrideStartsAndRejectsAnythingButTrueOrFalse() {
    var logging = new Levels().set("org.springframework.web", LogLevel.DEBUG);
    assertThatCode(
      () -> new DebugLoggingGuard(new MockEnvironment().withProperty(DebugLoggingGuard.ALLOW, "true"), logging))
      .doesNotThrowAnyException();
    for (String value : List.of("yes", "TRUE", "1", ""))
      assertThatThrownBy(
        () -> new DebugLoggingGuard(new MockEnvironment().withProperty(DebugLoggingGuard.ALLOW, value), new Levels()))
        .hasMessageContaining("must be exactly true or false");
  }

  @Test
  void theMessageNamesLoggersAndSettingsOnly() {
    var logging = new Levels().set("dev.keynest", LogLevel.TRACE);
    assertThatThrownBy(() -> new DebugLoggingGuard(new MockEnvironment(), logging))
      .hasMessage("Debug logging can write secrets to the log, so Manager does not start with it on (dev.keynest). "
        + "Use INFO, or set KEYNEST_LOGGING_ALLOW_DEBUG=true for a debugging session.");
    assertThat(DebugLoggingGuard.verbose(new Levels())).isEmpty();
  }

  /** A logging system with Logback's inheritance: a logger without its own level takes its nearest parent's. */
  static final class Levels extends LoggingSystem {
    private final Map<String, LogLevel> configured = new LinkedHashMap<>();

    Levels() {
      configured.put(ROOT_LOGGER_NAME, LogLevel.INFO);
    }

    Levels set(String name, LogLevel level) {
      configured.put(name, level);
      return this;
    }

    private LogLevel effective(String name) {
      for (String current = name;; current = current.contains(".")
        ? current.substring(0, current.lastIndexOf('.'))
        : ROOT_LOGGER_NAME) {
        if (configured.containsKey(current))
          return configured.get(current);
        if (current.equals(ROOT_LOGGER_NAME))
          return LogLevel.INFO;
      }
    }

    @Override
    public void beforeInitialize() {
    }

    @Override
    public void setLogLevel(String name, LogLevel level) {
      configured.put(name, level);
    }

    @Override
    public List<LoggerConfiguration> getLoggerConfigurations() {
      var all = new ArrayList<LoggerConfiguration>();
      for (String name : configured.keySet())
        all.add(getLoggerConfiguration(name));
      return all;
    }

    @Override
    public LoggerConfiguration getLoggerConfiguration(String name) {
      return new LoggerConfiguration(name, configured.get(name), effective(name));
    }
  }
}
