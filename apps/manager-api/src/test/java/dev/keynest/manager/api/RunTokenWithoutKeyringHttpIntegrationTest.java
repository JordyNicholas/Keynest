package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;

/**
 * ADR-0043 §3 and §4 with the keyring and the rollback anchor off: the token is sealed under the environment key, and a
 * damaged item or one whose kind was changed is still refused, by the seal and the kind check alone.
 */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.browser-session.enabled=true",
  "keynest.browser-session.origin=https://keynest.example", "keynest.run-tokens.enabled=true",
  "keynest.keyring.enabled=false", "keynest.vault.anchor.enabled=false", "keynest.vault.allow-demo-key=false",
  "keynest.vault.key-hex=6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b6b",
  "spring.datasource.url=jdbc:h2:mem:run-token-no-keyring;MODE=PostgreSQL;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc
class RunTokenWithoutKeyringHttpIntegrationTest extends RunTokenHttpSupport {
  @Test
  void aDamagedItemAndOneOfAnotherKindAreRefusedWithoutTheAnchor() throws Exception {
    Owner owner = owner();
    Signed browser = browserSignInPasswordOnly(owner.email());
    UUID damaged = item(browser, "Damaged", SECRET, null);
    UUID mismatched = item(browser, "Mismatched", "sk_synthetic_0123456789", "api-token");
    Made made = made(browser, wanted("DAMAGED", damaged, "MISMATCHED", mismatched));
    assertThat(run(made.token()).getStatus()).isEqualTo(200);

    byte[] envelope = jdbc.queryForObject("SELECT envelope_bytes FROM vault_items WHERE id = ?", byte[].class, damaged);
    byte[] broken = envelope.clone();
    broken[broken.length - 1] ^= 1;
    jdbc.update("UPDATE vault_items SET envelope_bytes = ? WHERE id = ?", broken, damaged);
    refused(made, "[\"DAMAGED\"]");
    jdbc.update("UPDATE vault_items SET envelope_bytes = ? WHERE id = ?", envelope, damaged);
    jdbc.update("UPDATE vault_items SET kind = 'login' WHERE id = ?", mismatched);
    refused(made, "[\"MISMATCHED\"]");
    jdbc.update("UPDATE vault_items SET kind = 'api-token' WHERE id = ?", mismatched);
    assertThat(run(made.token()).getStatus()).isEqualTo(200);
  }

  private void refused(Made made, String variables) throws Exception {
    var answer = run(made.token());
    assertThat(answer.getStatus()).isEqualTo(409);
    assertThat(body(answer).path("variables").toString()).isEqualTo(variables);
  }
}
