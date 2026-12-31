package dev.keynest.manager.api;

import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = "spring.datasource.url=jdbc:h2:mem:saved-ai-key-http;MODE=PostgreSQL;DB_CLOSE_DELAY=-1")
class H2SavedAiKeyHttpIntegrationTest extends SavedAiKeyHttpContract {
}
