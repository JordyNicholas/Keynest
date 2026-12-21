package dev.keynest.manager.tools;

import dev.keynest.manager.http.ApiPaths;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.is;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * ADR-0033 §5, T08: {@code /tools/health} says {@code demoKey: false} and {@code developmentTools: false} on a host
 * with its own vault key and no demo seal and open, so the HTTPS ingress checker passes it, and true otherwise.
 */
class ToolsHealthRealKeyTest {

  private static final String REAL_KEY = "5a1f3c7e9b2d4f6081a3c5e7f9b1d3f5a7c9e1b3d5f7a9c1e3b5d7f9a1c3e5b7";

  @Nested
  @SpringBootTest(properties = {"keynest.keyring.enabled=false", "keynest.vault.key-hex=" + REAL_KEY,
    "keynest.vault.key-id=real-key", "keynest.tools.demo.enabled=false"})
  @AutoConfigureMockMvc
  class KeyringOff {

    @Autowired
    MockMvc mockMvc;

    @Test
    void reportsNoDemoKeyAndNoDevelopmentTools() throws Exception {
      mockMvc.perform(get(ApiPaths.TOOLS_HEALTH)).andExpect(status().isOk()).andExpect(jsonPath("$.demoKey", is(false)))
        .andExpect(jsonPath("$.developmentTools", is(false)));
    }
  }

  @Nested
  @SpringBootTest(properties = {"keynest.vault.key-hex=" + REAL_KEY, "keynest.vault.key-id=real-key",
    "keynest.tools.public-access=off"})
  @AutoConfigureMockMvc
  class KeyringOnToolsOff {

    @Autowired
    MockMvc mockMvc;

    /** The keyring imported a real key, so it holds no demo mark; demo tools are on but the tools answer 404. */
    @Test
    void reportsNoDemoKeyAndNoDevelopmentTools() throws Exception {
      mockMvc.perform(get(ApiPaths.TOOLS_HEALTH)).andExpect(status().isOk()).andExpect(jsonPath("$.demoKey", is(false)))
        .andExpect(jsonPath("$.developmentTools", is(false)));
    }
  }

  @Nested
  @SpringBootTest(properties = {"keynest.keyring.enabled=false", "keynest.tools.public-access=signed-in"})
  @AutoConfigureMockMvc
  class KeyringOffDemoKeySignedIn {

    @Autowired
    MockMvc mockMvc;

    /** The demo environment key with the keyring off, and demo tools that answer signed-in owners. */
    @Test
    void reportsTheDemoKeyAndDevelopmentTools() throws Exception {
      mockMvc.perform(get(ApiPaths.TOOLS_HEALTH)).andExpect(status().isOk()).andExpect(jsonPath("$.demoKey", is(true)))
        .andExpect(jsonPath("$.developmentTools", is(true)));
    }
  }
}
