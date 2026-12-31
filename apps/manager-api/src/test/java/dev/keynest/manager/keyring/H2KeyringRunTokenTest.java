package dev.keynest.manager.keyring;

import java.util.List;

class H2KeyringRunTokenTest extends KeyringRunTokenContract {
  @Override
  List<String> database(String name) {
    return List.of("--spring.datasource.url=jdbc:h2:mem:" + name + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
  }
}
