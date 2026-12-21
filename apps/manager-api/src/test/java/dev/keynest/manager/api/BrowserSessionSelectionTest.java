package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import dev.keynest.manager.config.BrowserSessionProperties;
import dev.keynest.manager.http.ApiPaths;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.test.web.servlet.MockMvc;

/**
 * #413, D20: without an origin, the {@code auto} default leaves browser sessions off; an enabled mode needs one canonical
 * HTTPS origin.
 */
@SpringBootTest(properties = "keynest.rate-limit.enabled=false")
@AutoConfigureMockMvc
class BrowserSessionSelectionTest {
  @Autowired
  MockMvc http;
  @Autowired
  ApplicationContext context;

  @Test
  void browserRoutesDoNotExistByDefault() throws Exception {
    assertThat(context.getEnvironment().getProperty("keynest.browser-session.enabled")).isEqualTo("false");
    assertThat(context.getBeansOfType(BrowserSessionConfiguration.class)).isEmpty();
    var unknown = http.perform(post(ApiPaths.API_V1 + "/not-a-route").header("Origin", "https://keynest.example")
      .header("X-Keynest-Browser", "1").contentType("application/json").content("{}")).andReturn().getResponse();
    assertThat(context.getBeansOfType(BrowserClearOnlyConfiguration.class)).isEmpty();
    for (String path : List.of(ApiPaths.BROWSER_BOOTSTRAP, ApiPaths.BROWSER_LOGIN, ApiPaths.BROWSER_LOGOUT,
      ApiPaths.BROWSER_CLEAR)) {
      var response = http.perform(post(path).header("Origin", "https://keynest.example")
        .header("X-Keynest-Browser", "1").contentType("application/json").content("{}")).andReturn().getResponse();
      assertThat(response.getStatus()).as(path).isEqualTo(unknown.getStatus());
      assertThat(response.getHeaders("Set-Cookie")).as(path).isEmpty();
    }
  }

  @Test
  void flagMustBeExactlyTrueOrFalse() {
    for (String value : List.of("1", "on", "yes", "TRUE", "True", " true", ""))
      assertThatThrownBy(() -> new dev.keynest.manager.config.BrowserSessionSelectionValidator(
        new org.springframework.mock.env.MockEnvironment().withProperty("keynest.browser-session.enabled", value)))
        .as("[" + value + "]").isInstanceOf(IllegalStateException.class).hasNoCause();
    for (String value : List.of("true", "false"))
      new dev.keynest.manager.config.BrowserSessionSelectionValidator(
        new org.springframework.mock.env.MockEnvironment().withProperty("keynest.browser-session.enabled", value));
    new dev.keynest.manager.config.BrowserSessionSelectionValidator(new org.springframework.mock.env.MockEnvironment());
  }

  @Test
  void autoFollowsTheOriginAndExplicitValuesAreKept() {
    for (String origin : List.of("https://keynest.example", "https://keynest.example:8443"))
      assertThat(resolved("auto", origin)).as(origin).isEqualTo("true");
    for (String origin : new String[]{null, "", "  "})
      assertThat(resolved("auto", origin)).as("[" + origin + "]").isEqualTo("false");
    // An explicit choice wins over the origin, so rollback (false with the origin kept) still works.
    assertThat(resolved("false", "https://keynest.example")).isEqualTo("false");
    assertThat(resolved("true", "")).isEqualTo("true");
    // Anything else is left as given, for the validator to refuse; resolution is exact and case-sensitive.
    for (String value : List.of("AUTO", "Auto", " auto", ""))
      assertThat(resolved(value, "https://keynest.example")).as("[" + value + "]").isEqualTo(value);
    var unresolved = new org.springframework.mock.env.MockEnvironment().withProperty("keynest.browser-session.enabled",
      "auto");
    assertThatThrownBy(() -> new dev.keynest.manager.config.BrowserSessionSelectionValidator(unresolved))
      .as("unresolved auto").isInstanceOf(IllegalStateException.class);
  }

  private static String resolved(String enabled, String origin) {
    var environment = new org.springframework.mock.env.MockEnvironment().withProperty("keynest.browser-session.enabled",
      enabled);
    if (origin != null)
      environment.setProperty("keynest.browser-session.origin", origin);
    new dev.keynest.manager.config.BrowserSessionModeResolver().postProcessEnvironment(environment, null);
    return environment.getProperty("keynest.browser-session.enabled");
  }

  @Test
  void maintenanceDelayMustBeABoundedIsoDuration() {
    for (String value : List.of("30", "30s", "PT0S", "PT0.5S", "PT2H", "-PT30S", ""))
      assertThatThrownBy(() -> new dev.keynest.manager.config.BrowserSessionSelectionValidator(
        new org.springframework.mock.env.MockEnvironment().withProperty("keynest.browser-session.maintenance-delay",
          value)))
        .as("[" + value + "]").isInstanceOf(IllegalStateException.class).hasNoCause().hasMessageContaining("ISO-8601");
    for (String value : List.of("PT1S", "PT2S", "PT30S", "PT1H"))
      new dev.keynest.manager.config.BrowserSessionSelectionValidator(new org.springframework.mock.env.MockEnvironment()
        .withProperty("keynest.browser-session.maintenance-delay", value));
  }

  @Test
  void enabledModeRequiresOneCanonicalHttpsOrigin() {
    for (String origin : List.of("", "http://keynest.example", "https://Keynest.example", "https://keynest.example/",
      "https://keynest.example:443", "https://user@keynest.example", "https://keynest.example.", "*")) {
      var properties = new BrowserSessionProperties();
      properties.setEnabled(true);
      properties.setOrigin(origin);
      assertThatThrownBy(() -> new BrowserSessionConfiguration().browserLifecycle(properties, null, null, null, null,
        null, null, null, null, null, null, null)).as(origin).isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("canonical HTTPS origin").hasNoCause();
    }
  }
}
