package dev.keynest.manager.api;

import org.springframework.boot.test.context.SpringBootTest;

/** T11 canary journey with the body-logging loggers forced to TRACE too: every request and answer object is printed. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
  "spring.datasource.url=jdbc:h2:mem:secret-canary-worst;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
  "logging.level.dev.keynest=TRACE", "logging.level.org.springframework.security=TRACE",
  "logging.level.org.springframework.web=TRACE", "logging.level.org.springframework.http=TRACE",
  "logging.level.org.springframework.web.servlet.mvc.method.annotation=TRACE",
  "logging.level.org.springframework.web.method=TRACE", "logging.level.org.apache.coyote=DEBUG",
  "logging.level.org.apache.catalina=DEBUG", "keynest.logging.allow-debug=true"})
class SecretCanaryWorstCaseTest extends SecretCanaryLoggingHttpContract {
}
