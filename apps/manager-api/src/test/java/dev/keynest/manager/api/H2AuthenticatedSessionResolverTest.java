package dev.keynest.manager.api;

import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:session-resolver;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1")
class H2AuthenticatedSessionResolverTest extends AuthenticatedSessionResolverContract {
}
