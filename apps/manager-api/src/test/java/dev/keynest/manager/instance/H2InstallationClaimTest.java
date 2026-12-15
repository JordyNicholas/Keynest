package dev.keynest.manager.instance;

import java.util.UUID;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class H2InstallationClaimTest extends InstallationClaimContract {
  @Override
  DriverManagerDataSource migratedDatabase() {
    String url = "jdbc:h2:mem:claim-" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    return migrate(new DriverManagerDataSource(url, "sa", ""));
  }

  @Override
  boolean takeoverWaitsForWriters() {
    return false;
  }
}
