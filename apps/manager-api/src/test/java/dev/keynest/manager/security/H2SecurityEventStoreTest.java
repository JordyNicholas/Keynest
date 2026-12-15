package dev.keynest.manager.security;

import java.util.UUID;

class H2SecurityEventStoreTest extends SecurityEventStoreContract {
  @Override
  String[] database() {
    return new String[]{"jdbc:h2:mem:security-events-" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa",
      ""};
  }
}
