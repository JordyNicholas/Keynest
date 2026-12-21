package dev.keynest.manager.tools;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;

@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.tools.public-access=off"})
@AutoConfigureMockMvc
class PublicToolsOffTest extends PublicToolsAccessContract {
  @Override
  int anonymous() {
    return 404;
  }

  @Override
  int signedIn() {
    return 404;
  }
}
