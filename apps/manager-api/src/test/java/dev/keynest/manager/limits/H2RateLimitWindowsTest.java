package dev.keynest.manager.limits;

import com.zaxxer.hikari.HikariConfig;

class H2RateLimitWindowsTest extends RateLimitWindowsContract {
  private HikariConfig database;

  @Override
  HikariConfig database() {
    if (database == null)
      database = LimitsFixture.h2();
    return database;
  }
}
