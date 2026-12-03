package dev.keynest.manager.auth.verification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

/** ADR-0023 §5: the development log transport is accepted only in its exact safe combination. */
class LogVerificationMailTest {
  private static final Predicate<String> DEV = Set.of("dev")::contains;
  private final ListAppender<ILoggingEvent> log = new ListAppender<>();
  private final Logger logger = (Logger) LoggerFactory.getLogger("keynest.dev-mail");

  @BeforeEach
  void capture() {
    log.start();
    logger.addAppender(log);
  }

  @AfterEach
  void release() {
    logger.detachAppender(log);
  }

  private static Map<String, String> settings(String origin) {
    var values = new HashMap<String, String>();
    values.put(LogVerificationMail.TRANSPORT, "log");
    values.put("keynest.verification-mail.web-origin", origin);
    return values;
  }

  private static VerificationDelivery delivery() {
    return VerificationDelivery.mint(UUID.randomUUID(), UUID.randomUUID(),
      new VerificationRequest(VerificationRequest.Purpose.NEW_ACCOUNT, "dev@example.invalid", "dev@example.invalid",
        null),
      Instant.now().plusSeconds(600));
  }

  @Test
  void transportSelectionIsExplicitAndUnknownValuesFailClosed() {
    assertThat(LogVerificationMail.requested(name -> null)).isFalse();
    assertThat(LogVerificationMail.requested(name -> "")).isFalse();
    assertThat(LogVerificationMail.requested(name -> "smtp")).isFalse();
    assertThat(LogVerificationMail.requested(name -> "log")).isTrue();
    for (String value : List.of("LOG", "console", "log ", "smtp,log"))
      assertThatThrownBy(() -> LogVerificationMail.requested(name -> value)).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void acceptsOnlyLoopbackHttpOrigins() {
    assertThat(LogVerificationMail.loopbackOrigin("http://localhost:4200")).isEqualTo("http://localhost:4200");
    assertThat(LogVerificationMail.loopbackOrigin("http://127.0.0.1/")).isEqualTo("http://127.0.0.1");
    assertThat(LogVerificationMail.loopbackOrigin("http://[::1]:8443")).isEqualTo("http://[::1]:8443");
    for (String refused : List.of("https://localhost:4200", "http://example.com", "http://localhost.example.com",
      "http://127.0.0.2", "http://0.0.0.0", "http://localhost/app", "http://user@localhost", "http://localhost?x=1",
      "http://localhost#x", "http://localhost:0", "http://localhost:70000", "localhost:4200", "", " http://localhost"))
      assertThat(LogVerificationMail.loopbackOrigin(refused)).as(refused).isNull();
    assertThat(LogVerificationMail.loopbackOrigin(null)).isNull();
  }

  @Test
  void refusesEveryUnsafeCombinationWithoutLoggingTheBanner() {
    var local = settings("http://localhost:4200");
    assertThatThrownBy(() -> LogVerificationMail.create(local::get, profile -> false))
      .isInstanceOf(IllegalStateException.class).hasMessageContaining("dev profile");
    assertThatThrownBy(() -> LogVerificationMail.create(local::get, Set.of("dev", "prod")::contains))
      .isInstanceOf(IllegalStateException.class).hasMessageContaining("prod");
    assertThatThrownBy(() -> LogVerificationMail.create(settings("https://keynest.example")::get, DEV))
      .isInstanceOf(IllegalStateException.class).hasMessageContaining("web-origin");
    for (String smtp : List.of("host", "port", "username", "password", "sender", "tls-mode")) {
      var mixed = settings("http://localhost:4200");
      mixed.put("keynest.verification-mail." + smtp, "x");
      assertThatThrownBy(() -> LogVerificationMail.create(mixed::get, DEV)).as(smtp)
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("SMTP");
    }
    assertThat(log.list).isEmpty();
  }

  @Test
  void logsTheBannerAndEachEligibleLinkOnce() {
    var mail = LogVerificationMail.create(settings("http://localhost:4200")::get, DEV);
    assertThat(mail.readiness()).isEqualTo(VerificationMail.Readiness.READY);
    assertThat(log.list).singleElement().satisfies(event -> {
      assertThat(event.getLevel().toString()).isEqualTo("WARN");
      assertThat(event.getFormattedMessage()).contains("DEVELOPMENT MAIL TRANSPORT ENABLED");
    });
    try (var delivery = delivery()) {
      String[] token = new String[1];
      delivery.useToken(value -> token[0] = new String(value));
      assertThat(mail.send(delivery, () -> true)).isEqualTo(VerificationMail.Result.SENT);
      assertThat(log.list).hasSize(2);
      assertThat(log.list.get(1).getFormattedMessage()).isEqualTo("DEVELOPMENT MAIL for dev@example.invalid "
        + "(NEW_ACCOUNT): http://localhost:4200/verify-email#purpose=NEW_ACCOUNT&token=" + token[0]);
    }
  }

  @Test
  void ineligibleOrClosedDeliveriesAreSuppressedAndNotLogged() {
    var mail = LogVerificationMail.create(settings("http://127.0.0.1")::get, DEV);
    try (var delivery = delivery()) {
      assertThat(mail.send(delivery, () -> false)).isEqualTo(VerificationMail.Result.SUPPRESSED);
    }
    var closed = delivery();
    closed.close();
    assertThat(mail.send(closed, () -> true)).isEqualTo(VerificationMail.Result.SUPPRESSED);
    assertThat(log.list).hasSize(1);
    assertThat(mail).hasToString("LogVerificationMail[redacted]");
  }

  @Test
  void springWiringFailsStartupOutsideDevAndStartsThePollerInDev() {
    var runner = new ApplicationContextRunner().withUserConfiguration(VerificationMailConfiguration.class)
      .withBean(VerificationDispatcher.class, () -> org.mockito.Mockito.mock(VerificationDispatcher.class))
      .withPropertyValues("keynest.verification-mail.transport=log",
        "keynest.verification-mail.web-origin=http://localhost:4200");
    runner.run(context -> assertThat(context).hasFailed());
    runner.withPropertyValues("spring.profiles.active=dev,prod").run(context -> assertThat(context).hasFailed());
    runner.withPropertyValues("spring.profiles.active=dev").run(context -> {
      assertThat(context).hasNotFailed();
      assertThat(context.getBean(VerificationMail.class)).isInstanceOf(LogVerificationMail.class);
      assertThat(context).hasSingleBean(VerificationDeliverySchedule.class);
    });
    new ApplicationContextRunner().withUserConfiguration(VerificationMailConfiguration.class)
      .withBean(VerificationDispatcher.class, () -> org.mockito.Mockito.mock(VerificationDispatcher.class))
      .withPropertyValues("keynest.verification-mail.transport=console")
      .run(context -> assertThat(context).hasFailed());
  }

  @Test
  void noShippedDeploymentFileActivatesTheDevProfileOrTheLogTransport() throws Exception {
    Path root = Path.of("../..").toAbsolutePath().normalize();
    try (Stream<Path> files = Stream.concat(Files.list(root.resolve("deploy")),
      Stream.of(root.resolve("compose.preview.yml"), root.resolve("vercel.json"),
        root.resolve("apps/manager-api/src/main/resources/application.properties"),
        root.resolve("apps/manager-api/src/main/resources/application-docker.properties")))) {
      for (Path file : files.filter(Files::isRegularFile).toList()) {
        String text = Files.readString(file);
        assertThat(text).as(file.toString()).doesNotContainPattern("(?i)profiles[._]active[^\\n]*\\bdev\\b")
          .doesNotContainIgnoringCase("VERIFICATION_MAIL_TRANSPORT").doesNotContain("verification-mail.transport");
      }
    }
  }
}
