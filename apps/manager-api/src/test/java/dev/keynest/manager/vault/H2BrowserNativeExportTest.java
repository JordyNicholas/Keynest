package dev.keynest.manager.vault;

/**
 * The export's own checks on changed rows, with the rollback anchor off so a changed row reaches them; the anchor's
 * refusal of exports is covered by {@code VaultAnchorReadIntegrationTest}.
 */
@org.springframework.boot.test.context.SpringBootTest(properties = {
  "spring.datasource.url=jdbc:h2:mem:browser-native-export;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
  "keynest.vault.anchor.enabled=false", "keynest.password-hashing.max-concurrent=4"})
class H2BrowserNativeExportTest extends BrowserNativeExportContract {
}
