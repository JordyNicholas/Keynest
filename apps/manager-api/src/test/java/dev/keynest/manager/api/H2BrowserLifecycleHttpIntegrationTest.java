package dev.keynest.manager.api;

import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = "spring.datasource.url=jdbc:h2:mem:browser-lifecycle;MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
class H2BrowserLifecycleHttpIntegrationTest extends BrowserLifecycleHttpContract {
}
