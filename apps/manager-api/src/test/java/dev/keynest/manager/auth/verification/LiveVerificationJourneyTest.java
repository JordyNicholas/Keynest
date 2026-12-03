package dev.keynest.manager.auth.verification;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.security.PasswordHashingService;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SSLContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@SpringBootTest(properties = {
  "spring.datasource.url=jdbc:h2:mem:live-verification;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
  "keynest.rate-limit.enabled=false"})
@AutoConfigureMockMvc(print = org.springframework.boot.webmvc.test.autoconfigure.MockMvcPrint.NONE)
@Import(LiveVerificationJourneyTest.FixtureTrust.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@ExtendWith(OutputCaptureExtension.class)
class LiveVerificationJourneyTest {
  static SSLContext tls;
  static LoopbackSmtp sink;
  static Path temporary;
  @DynamicPropertySource
  static void configuration(DynamicPropertyRegistry registry) throws Exception {
    temporary = Files.createTempDirectory("keynest-live-mail-");
    tls = EphemeralMailTls.create(temporary);
    sink = new LoopbackSmtp(tls, false, LoopbackSmtp.Mode.NORMAL, 2);
    registry.add("keynest.verification-mail.host", () -> "localhost");
    registry.add("keynest.verification-mail.port", () -> Integer.toString(sink.server.getLocalPort()));
    registry.add("keynest.verification-mail.username", () -> "fixture-user");
    registry.add("keynest.verification-mail.password", () -> "disposable-fixture-password");
    registry.add("keynest.verification-mail.sender", () -> "Keynest@Example.Invalid");
    registry.add("keynest.verification-mail.web-origin", () -> "https://keynest.example.invalid");
    registry.add("keynest.verification-mail.tls-mode", () -> "STARTTLS");
  }
  @TestConfiguration(proxyBeanMethods = false)
  static class FixtureTrust {
    @Bean
    @Primary
    SmtpVerificationMail isolatedFixtureMail(Environment environment) {
      return new SmtpVerificationMail(VerificationMailSettings.read(environment::getProperty), tls.getSocketFactory(),
        java.time.Duration.ofSeconds(2), java.time.Duration.ofSeconds(5));
    }
  }
  @Autowired
  MockMvc mvc;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  PasswordHashingService passwords;
  @Autowired
  AuthService auth;
  private final ObjectMapper json = new ObjectMapper();

  @Test
  void actualHttpQueueScheduledTlsMailAndExplicitActivationAndOwnerConfirmation(CapturedOutput output)
    throws Exception {
    String address = "Owner+Tag@Example.Invalid";
    mvc
      .perform(post(ApiPaths.REGISTRATION_REQUEST).contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsString(Map.of("email", address))))
      .andExpect(status().isAccepted()).andExpect(header().string("Cache-Control", "no-store"))
      .andExpect(jsonPath("$.token").doesNotExist());
    String signup = nextToken("NEW_ACCOUNT");
    mvc
      .perform(post(ApiPaths.REGISTRATION_ACTIVATE).contentType(MediaType.APPLICATION_JSON)
        .content(json.writeValueAsString(Map.of("token", signup, "newPassword", "Chosen after mailbox proof!42"))))
      .andExpect(status().isNoContent()).andExpect(header().doesNotExist("Set-Cookie"))
      .andExpect(result -> assertThat(result.getResponse().getContentAsString().isEmpty()).isTrue());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM auth_sessions", Integer.class)).isZero();
    assertThat(auth.login(address, "Chosen after mailbox proof!42").userId()).isNotNull();
    UUID id = UUID.randomUUID();
    String legacy = "legacy-" + id + "@example.invalid";
    jdbc.update("INSERT INTO users (id,email,password_hash,created_at,legacy_access_granted) VALUES (?,?,?,?,TRUE)", id,
      legacy, passwords.hash(dev.keynest.manager.security.PasswordHashingService.Work.startup(), "old"),
      Instant.now().atOffset(ZoneOffset.UTC));
    var owner = auth.login(legacy, "old");
    mvc
      .perform(post(ApiPaths.OWNER_VERIFICATION_REQUEST).header("Authorization", owner.token())
        .contentType(MediaType.APPLICATION_JSON).content("{\"currentPassword\":\"old\"}"))
      .andExpect(status().isAccepted());
    String proof = nextToken("EXISTING_OWNER");
    mvc
      .perform(post(ApiPaths.OWNER_VERIFICATION_CONFIRM).header("Authorization", owner.token())
        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("token", proof))))
      .andExpect(status().isNoContent());
    assertThat(auth.requireUser(owner.token()).isEmailVerified()).isTrue();
    assertThat(sink.messages.get()).isEqualTo(2);
    assertThat(sink.authenticatedOverTls).isTrue();
    assertThat(output.getAll().contains(signup) || output.getAll().contains(proof))
      .as("no raw link proof in ordinary logs").isFalse();
    assertThat(output.getAll().contains("Chosen after mailbox proof!42")).as("no chosen password in ordinary logs")
      .isFalse();
  }
  private String nextToken(String purpose) throws Exception {
    String raw = sink.capturedMessages.poll(8, TimeUnit.SECONDS);
    if (raw == null)
      throw new IllegalStateException("Disposable verification message did not arrive");
    MimeMessage message = new MimeMessage(Session.getInstance(new Properties()),
      new ByteArrayInputStream(raw.getBytes(StandardCharsets.US_ASCII)));
    String text = (String) message.getContent();
    String link = text.lines()
      .filter(line -> line.startsWith("https://keynest.example.invalid/verify-email#purpose=" + purpose + "&token="))
      .findFirst().orElseThrow(() -> new IllegalStateException("Missing fixed verification fixture link"));
    String token = link.substring(link.indexOf("&token=") + 7);
    assertThat(token.matches("[A-Za-z0-9_-]{43}")).isTrue();
    return token;
  }
  @AfterAll
  static void closeFixture() throws Exception {
    if (sink != null)
      sink.close();
    if (temporary != null)
      Files.deleteIfExists(temporary);
  }
}
