package dev.keynest.manager.config;

import java.util.List;
import java.util.TreeSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggerConfiguration;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.core.env.Environment;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

/**
 * ADR-0033 §5, T11: refuses to start when the logs could carry secrets. Framework debug logging prints request and
 * response objects and headers, so the API does not start with {@code DEBUG} or {@code TRACE} on the root logger or on
 * Keynest's, Spring Security's, Spring web's or Tomcat's loggers, or with Spring's request-detail logging on, unless the operator
 * sets {@code KEYNEST_LOGGING_ALLOW_DEBUG=true} for a debugging session; it then warns once, naming the loggers. The
 * loggers that print request and response bodies stay at {@code INFO} in {@code application.properties} either way.
 * The check reads the levels the logging system actually applied, so it covers every way of setting them, and it is
 * never lazy, so lazy initialization cannot skip it.
 */
@Component
@Lazy(false)
public final class DebugLoggingGuard {
  static final String ALLOW = "keynest.logging.allow-debug";
  static final List<String> GUARDED = List.of("dev.keynest", "org.springframework.security", "org.springframework.web",
    "org.springframework.http", "org.apache.coyote", "org.apache.tomcat", "org.apache.catalina");
  static final List<String> REQUEST_DETAILS = List.of("spring.mvc.log-request-details",
    "spring.codec.log-request-details");
  private static final Logger LOG = LoggerFactory.getLogger(DebugLoggingGuard.class);

  public DebugLoggingGuard(Environment environment, LoggingSystem logging) {
    String allow = environment.getProperty(ALLOW, "false");
    if (!allow.equals("true") && !allow.equals("false"))
      throw new IllegalStateException(ALLOW + " must be exactly true or false");
    var found = verbose(logging);
    for (String detail : REQUEST_DETAILS)
      if (environment.getProperty(detail, Boolean.class, false))
        found.add(detail);
    if (found.isEmpty())
      return;
    if (allow.equals("false"))
      throw new IllegalStateException(
        "Debug logging can write secrets to the log, so Manager does not start with it on (" + String.join(", ", found)
          + "). Use INFO, or set KEYNEST_LOGGING_ALLOW_DEBUG=true for a debugging session.");
    LOG.warn("Debug logging is on for {} (KEYNEST_LOGGING_ALLOW_DEBUG=true). Logs may hold secrets: turn it off and "
      + "delete them after debugging.", String.join(", ", found));
  }

  /**
   * The root logger and each guarded logger at its effective level (which also catches a parent such as
   * {@code org.springframework} set to DEBUG), and any logger below a guarded one that is itself set to DEBUG or TRACE.
   */
  static TreeSet<String> verbose(LoggingSystem logging) {
    var found = new TreeSet<String>();
    for (String name : names()) {
      LoggerConfiguration configuration = logging.getLoggerConfiguration(name);
      if (configuration != null && isVerbose(configuration.getEffectiveLevel()))
        found.add(name);
    }
    for (LoggerConfiguration configuration : logging.getLoggerConfigurations()) {
      String name = configuration.getName();
      if (isVerbose(configuration.getConfiguredLevel())
        && GUARDED.stream().anyMatch(prefix -> name.equals(prefix) || name.startsWith(prefix + ".")))
        found.add(name);
    }
    return found;
  }

  private static List<String> names() {
    var names = new java.util.ArrayList<String>();
    names.add(LoggingSystem.ROOT_LOGGER_NAME);
    names.addAll(GUARDED);
    return names;
  }

  private static boolean isVerbose(LogLevel level) {
    return level == LogLevel.DEBUG || level == LogLevel.TRACE;
  }
}
