package dev.keynest.manager.auth;

@org.springframework.boot.test.context.SpringBootTest(properties = {
  "spring.datasource.url=jdbc:h2:mem:browser-owner-verification;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
  "keynest.password-hashing.max-concurrent=4"})
class H2BrowserOwnerVerificationTest extends BrowserOwnerVerificationContract {
}
