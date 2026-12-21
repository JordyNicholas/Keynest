package dev.keynest.manager.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import dev.keynest.manager.ManagerApiApplication;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.logging.LoggingSystem;

/** A real application start refuses debug logging, also with lazy initialization on (ADR-0033 §5, T11). */
class DebugLoggingGuardStartupTest {
  @AfterEach
  void restoreTheSharedLogLevel() {
    // Logging is shared by the test JVM: later contexts must not inherit the level this start raised.
    LoggingSystem.get(getClass().getClassLoader()).setLogLevel("dev.keynest", null);
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void startupStopsOnKeynestDebugLogging(boolean lazy) {
    var application = new SpringApplication(ManagerApiApplication.class);
    assertThatThrownBy(() -> application.run("--server.port=0", "--spring.main.lazy-initialization=" + lazy,
      "--spring.datasource.url=jdbc:h2:mem:debug-guard-" + lazy + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
      "--logging.level.dev.keynest=DEBUG")).satisfies(failure -> {
        Throwable root = failure;
        while (root.getCause() != null)
          root = root.getCause();
        assertThat(root).isInstanceOf(IllegalStateException.class).hasMessageContaining("(dev.keynest)")
          .hasMessageContaining("KEYNEST_LOGGING_ALLOW_DEBUG=true");
      });
  }
}
