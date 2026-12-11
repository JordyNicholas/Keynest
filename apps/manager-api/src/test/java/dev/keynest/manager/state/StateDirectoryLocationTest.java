package dev.keynest.manager.state;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class StateDirectoryLocationTest {

  @Test
  void aConfiguredPathWinsAndMustAlreadyExist() {
    StateDirectoryLocation location = StateDirectoryLocation.resolve(" /var/lib/keynest/state ", "jdbc:h2:mem:keynest",
      "/home/keynest");

    assertThat(location.path()).isEqualTo(Path.of("/var/lib/keynest/state"));
    assertThat(location.mayCreate()).isFalse();
    assertThat(location.temporary()).isFalse();
  }

  @Test
  void anInMemoryH2DatabaseGetsATemporaryDirectory() {
    for (String url : new String[]{"jdbc:h2:mem:keynest;MODE=PostgreSQL", "  JDBC:H2:MEM:other"}) {
      StateDirectoryLocation location = StateDirectoryLocation.resolve("", url, "/home/keynest");
      assertThat(location.temporary()).isTrue();
      assertThat(location.mayCreate()).isTrue();
    }
  }

  @Test
  void aPersistentDatabaseDefaultsToTheHomeDirectory() {
    for (String url : new String[]{"jdbc:postgresql://db/keynest", "jdbc:h2:file:/data/keynest", null}) {
      StateDirectoryLocation location = StateDirectoryLocation.resolve(null, url, "/home/keynest");
      assertThat(location.path()).isEqualTo(Path.of("/home/keynest/.keynest/state"));
      assertThat(location.mayCreate()).isTrue();
    }
  }

  @Test
  void noHomeDirectoryNeedsAConfiguredPath() {
    assertThatThrownBy(() -> StateDirectoryLocation.resolve("", "jdbc:postgresql://db/keynest", " "))
      .isInstanceOf(StateDirectoryException.class).hasMessageContaining("keynest.state-dir is required");
  }
}
