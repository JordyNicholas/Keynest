package dev.keynest.manager;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.io.TempDir;

/**
 * Two API servers sharing one H2 database in PostgreSQL mode (ADR-0027 evidence 1, local run). The database is a file
 * opened with {@code AUTO_SERVER} so that a second JVM can open it too.
 */
class H2TwoInstanceTest extends TwoInstanceContract {
  @TempDir
  static Path files;

  @Override
  List<String> database(String name) {
    return List.of("--spring.datasource.url=jdbc:h2:file:" + files.resolve(name) + ";MODE=PostgreSQL;AUTO_SERVER=TRUE");
  }
}
