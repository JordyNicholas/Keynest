package dev.keynest.manager.keyring;

import org.springframework.boot.test.context.SpringBootTest;

/** The data key suite with the rollback anchor off; {@link H2UserDataKeyAnchorTest} runs it with the anchor on. */
@SpringBootTest(properties = {"keynest.keyring.enabled=true", "keynest.vault.anchor.enabled=false",
  "spring.datasource.url=jdbc:h2:mem:datakeys-${random.uuid};MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
  "keynest.rate-limit.enabled=false", "keynest.keyring.reseal.interval-millis=3600000"})
class H2UserDataKeyTest extends UserDataKeyContract {
}
