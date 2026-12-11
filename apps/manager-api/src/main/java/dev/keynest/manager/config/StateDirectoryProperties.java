package dev.keynest.manager.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Where Keynest keeps security state that must not live in the database (ADR-0025 §2). */
@ConfigurationProperties(prefix = "keynest")
public class StateDirectoryProperties {

  /**
   * The state directory ({@code KEYNEST_STATE_DIR}). Blank selects the default: a temporary directory for an in-memory
   * H2 database, otherwise {@code ~/.keynest/state}. The API image sets {@code /var/lib/keynest/state}.
   */
  private String stateDir = "";

  public String getStateDir() {
    return stateDir;
  }

  public void setStateDir(String stateDir) {
    this.stateDir = stateDir;
  }
}
