package dev.keynest.manager.migration;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The application-only rollback that the operator pages describe: a release with one migration fewer starts on a
 * database the current release has migrated, because Flyway's defaults ignore an applied migration it does not know.
 * Validation and migration with the previous set must pass and change nothing.
 */
class PreviousReleaseSchemaTest {

  @Test
  void theReleaseBeforeTheNewestMigrationStartsOnTheMigratedDatabase(@TempDir Path previous) throws Exception {
    String url = "jdbc:h2:mem:previous-" + UUID.randomUUID()
      + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1";
    Flyway current = Flyway.configure().dataSource(url, "sa", "").locations("classpath:db/migration")
      .validateMigrationNaming(true).load();
    current.migrate();
    String newest = current.info().current().getVersion().getVersion();

    List<Path> migrations = migrations();
    Path newestFile = migrations.getLast();
    assertThat(newestFile.getFileName().toString()).startsWith("V" + newest + "__");
    for (Path migration : migrations.subList(0, migrations.size() - 1))
      Files.copy(migration, previous.resolve(migration.getFileName()));

    // The release also sets baseline-on-migrate, which only matters for a database without Flyway history; otherwise
    // it runs Flyway with these defaults, including ignoring applied migrations it does not have.
    Flyway older = Flyway.configure().dataSource(url, "sa", "").locations("filesystem:" + previous)
      .validateMigrationNaming(true).load();
    older.validate();
    assertThat(older.migrate().migrationsExecuted).isZero();
    assertThat(older.info().current().getVersion().getVersion()).isEqualTo(newest);
  }

  private static List<Path> migrations() throws URISyntaxException, java.io.IOException {
    Path directory = Paths.get(PreviousReleaseSchemaTest.class.getResource("/db/migration").toURI());
    try (Stream<Path> files = Files.list(directory)) {
      return files.filter(file -> file.getFileName().toString().matches("V\\d+__.*\\.sql"))
        .sorted(Comparator
          .comparingInt(file -> Integer.parseInt(file.getFileName().toString().replaceAll("^V(\\d+)__.*", "$1"))))
        .toList();
    }
  }
}
