package dev.keynest.manager.tools;

import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;

@SpringBootTest(properties = {"keynest.rate-limit.enabled=false", "keynest.tools.public-access=on"})
@AutoConfigureMockMvc
class PublicToolsOnTest extends PublicToolsAccessContract {
  @Override
  int anonymous() {
    return 200;
  }

  @Override
  int signedIn() {
    return 200;
  }
}
