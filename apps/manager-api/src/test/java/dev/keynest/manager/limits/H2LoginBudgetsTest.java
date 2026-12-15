package dev.keynest.manager.limits;

import com.zaxxer.hikari.HikariConfig;

class H2LoginBudgetsTest extends LoginBudgetsContract {
  private HikariConfig database;

  @Override
  HikariConfig database() {
    if (database == null)
      database = LimitsFixture.h2();
    return database;
  }
}
