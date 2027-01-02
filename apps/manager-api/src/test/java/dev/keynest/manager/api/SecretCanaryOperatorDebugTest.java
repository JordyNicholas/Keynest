package dev.keynest.manager.api;

import org.springframework.boot.test.context.SpringBootTest;

/** T11 canary journey with debug logging as an operator turns it on (the body-logging loggers stay at INFO). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
  "spring.datasource.url=jdbc:h2:mem:secret-canary-operator;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
  "logging.level.dev.keynest=TRACE", "logging.level.org.springframework.security=TRACE",
  "logging.level.org.springframework.web=TRACE", "logging.level.org.springframework.http=TRACE",
  "keynest.logging.allow-debug=true", "keynest.run-tokens.enabled=true", "keynest.ai.enabled=true",
  "keynest.ai.rules-suggest-enabled=true", "keynest.ai.breach-helper-enabled=true",
  "keynest.ai.rules-error-enabled=true"})
class SecretCanaryOperatorDebugTest extends SecretCanaryLoggingHttpContract {
}
