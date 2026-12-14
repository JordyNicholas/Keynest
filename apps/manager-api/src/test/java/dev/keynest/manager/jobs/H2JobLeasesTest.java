package dev.keynest.manager.jobs;

import java.util.UUID;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class H2JobLeasesTest extends JobLeasesContract {
  @Override
  DriverManagerDataSource migratedDatabase() {
    String url = "jdbc:h2:mem:job-leases-" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1";
    return migrate(new DriverManagerDataSource(url, "sa", ""));
  }
}
