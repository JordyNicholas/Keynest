package dev.keynest.manager.testing;

import org.springframework.test.context.DynamicPropertyRegistry;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * Test only: a new owner-only state directory for one Spring context on a persistent database. The keyring is on by
 * default (ADR-0026), and a persistent database otherwise selects {@code ~/.keynest/state}, which every context in the
 * test JVM would share; a second open context would then be refused by the state directory lock. The directory is
 * removed when the JVM exits.
 */
public final class TestStateDirectories {

  private TestStateDirectories() {
  }

  /** Registers {@code keynest.state-dir} for the context these dynamic properties belong to. */
  public static void register(DynamicPropertyRegistry registry) {
    String path = create().toString();
    registry.add("keynest.state-dir", () -> path);
  }

  private static Path create() {
    try {
      Path directory = Files.createTempDirectory("keynest-test-state-",
        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
      Runtime.getRuntime().addShutdownHook(new Thread(() -> deleteQuietly(directory)));
      return directory;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static void deleteQuietly(Path directory) {
    try (Stream<Path> paths = Files.walk(directory)) {
      paths.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
    } catch (IOException | RuntimeException e) {
      // Best effort at JVM exit: the directory is inside the temporary directory.
    }
  }
}
