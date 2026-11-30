package dev.keynest.manager.api;
import org.springframework.boot.test.context.SpringBootTest;
@SpringBootTest(properties = {
  "spring.datasource.url=jdbc:h2:mem:browser-signin;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1",
  "keynest.login-throttle.failure-limit=1"})
class H2BrowserSignInComponentsTest extends BrowserSignInComponentsContract {
}
