package dev.keynest.manager.vault;

class H2RestorePlansTest extends RestorePlansContract {
  @Override
  RestorePlansFixture database() {
    return RestorePlansFixture.h2();
  }
}
