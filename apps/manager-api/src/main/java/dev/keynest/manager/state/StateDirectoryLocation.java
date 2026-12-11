package dev.keynest.manager.state;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;

/**
 * Where the state directory is, and whether Keynest may create it (ADR-0025 §2).
 *
 * @param path      the directory, or {@code null} for a fresh temporary directory
 * @param mayCreate whether a missing directory is created (defaults only; a configured path must already exist)
 */
public record StateDirectoryLocation(Path path, boolean mayCreate) {

  static final String H2_IN_MEMORY_PREFIX = "jdbc:h2:mem:";

  /** True when this location is a fresh temporary directory that does not outlive the process. */
  public boolean temporary() {
    return path == null;
  }

  /**
   * Resolves the location from the configured value, the datasource URL and the user's home directory.
   *
   * <ol>
   * <li>A configured path is used as is and must already exist (the API image creates its default).</li>
   * <li>An in-memory H2 database gets a temporary directory, because the database does not survive a restart.</li>
   * <li>Otherwise {@code ~/.keynest/state}, created with mode {@code 0700} when missing.</li>
   * </ol>
   */
  public static StateDirectoryLocation resolve(String configured, String datasourceUrl, String userHome) {
    if (configured != null && !configured.isBlank())
      return new StateDirectoryLocation(Path.of(configured.strip()).toAbsolutePath().normalize(), false);
    if (datasourceUrl != null && datasourceUrl.strip().toLowerCase(Locale.ROOT).startsWith(H2_IN_MEMORY_PREFIX))
      return new StateDirectoryLocation(null, true);
    Objects.requireNonNull(userHome, "user.home");
    if (userHome.isBlank())
      throw new StateDirectoryException("keynest.state-dir is required: the user has no home directory");
    return new StateDirectoryLocation(Path.of(userHome, ".keynest", "state").toAbsolutePath().normalize(), true);
  }
}
