package dev.keynest.manager.keyring;

import org.springframework.boot.test.context.SpringBootTest;

/** ADR-0025 §2: the data key suite with the rollback anchor on, so data key reseals are recorded too. */
@SpringBootTest(properties = {"keynest.keyring.enabled=true", "keynest.vault.anchor.enabled=true",
  "spring.datasource.url=jdbc:h2:mem:datakeys-anchor-${random.uuid};MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
  "keynest.rate-limit.enabled=false", "keynest.keyring.reseal.interval-millis=3600000"})
class H2UserDataKeyAnchorTest extends UserDataKeyContract {

  @Override
  boolean anchored() {
    return true;
  }
}
