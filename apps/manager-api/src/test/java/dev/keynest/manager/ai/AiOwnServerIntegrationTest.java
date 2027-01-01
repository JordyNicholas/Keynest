package dev.keynest.manager.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.sun.net.httpserver.HttpServer;
import dev.keynest.manager.http.ApiPaths;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/** ADR-0042 §4: the operator's own servers from the settings an operator writes to the answer a user gets. */
@SpringBootTest(properties = {"keynest.ai.enabled=true", "keynest.ai.rules-suggest-enabled=true",
  "KEYNEST_AI_PROVIDERS=gemini", "KEYNEST_AI_CUSTOM_1_NAME=Wrong", "KEYNEST_AI_CUSTOM_1_URL=http://169.254.169.254/v1",
  "KEYNEST_AI_CUSTOM_1_MODEL=m", "KEYNEST_AI_CUSTOM_1_NETWORK=private", "KEYNEST_AI_CUSTOM_1_KEY=none",
  "KEYNEST_AI_CUSTOM_3_NAME=Rented server", "KEYNEST_AI_CUSTOM_3_URL=https://models.invalid/v1",
  "KEYNEST_AI_CUSTOM_3_MODEL=big-model", "KEYNEST_AI_CUSTOM_3_NETWORK=public", "KEYNEST_AI_CUSTOM_3_KEY=user"})
@AutoConfigureMockMvc
class AiOwnServerIntegrationTest {
  private static final AtomicInteger CALLS = new AtomicInteger();
  private static final HttpServer SERVER = server();

  @Autowired
  dev.keynest.manager.testing.TestAccounts accounts;
  @Autowired
  MockMvc mvc;
  private String bearer;

  private static HttpServer server() {
    try {
      var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
      byte[] answer = AiJson.MAPPER.writeValueAsBytes(Map.of("choices", List.of(Map.of("finish_reason", "stop",
        "message", Map.of("role", "assistant", "content", RulesFieldsFor.json("minlength: 10; required: digit;"))))));
      server.createContext("/v1/chat/completions", exchange -> {
        CALLS.incrementAndGet();
        exchange.getRequestBody().readAllBytes();
        exchange.sendResponseHeaders(200, answer.length);
        exchange.getResponseBody().write(answer);
        exchange.close();
      });
      server.start();
      return server;
    } catch (IOException failure) {
      throw new IllegalStateException(failure);
    }
  }

  @DynamicPropertySource
  static void homeServer(DynamicPropertyRegistry settings) {
    settings.add("KEYNEST_AI_CUSTOM_0_NAME", () -> "Home computer");
    settings.add("KEYNEST_AI_CUSTOM_0_URL", () -> "http://127.0.0.1:" + SERVER.getAddress().getPort() + "/v1");
    settings.add("KEYNEST_AI_CUSTOM_0_MODEL", () -> "qwen3:8b");
    settings.add("KEYNEST_AI_CUSTOM_0_NETWORK", () -> "private");
    settings.add("KEYNEST_AI_CUSTOM_0_KEY", () -> "none");
  }

  @AfterAll
  static void stop() {
    SERVER.stop(0);
  }

  @BeforeEach
  void signIn() throws Exception {
    CALLS.set(0);
    bearer = "Bearer "
      + accounts.register("ai-own-" + UUID.randomUUID() + "@example.com", "SyntheticMaster!42").token();
  }

  private String homeId() throws Exception {
    var offered = AiJson.MAPPER
      .readTree(mvc.perform(get(ApiPaths.ACCOUNT_PASSWORD_POLICY).header("Authorization", bearer)).andReturn()
        .getResponse().getContentAsByteArray())
      .get("aiProviders");
    return StreamSupport.stream(offered.spliterator(), false)
      .filter(provider -> "Home computer".equals(provider.get("name").textValue())).findFirst().orElseThrow().get("id")
      .textValue();
  }

  @Test
  void offersTheGoodOnesAfterTheReviewedOnesWithoutTheirAddresses() throws Exception {
    mvc.perform(get(ApiPaths.ACCOUNT_PASSWORD_POLICY).header("Authorization", bearer)).andExpect(status().isOk())
      .andExpect(jsonPath("$.aiProviders[*].name", contains("Google Gemini", "Home computer", "Rented server")))
      .andExpect(jsonPath("$.aiProviders[*].needsKey", contains(true, false, true)))
      .andExpect(jsonPath("$.aiProviders[*].checksKey", contains(true, false, false)))
      .andExpect(jsonPath("$.aiProviders[0].ownServer").doesNotExist())
      .andExpect(jsonPath("$.aiProviders[1].ownServer").value("private"))
      .andExpect(jsonPath("$.aiProviders[2].ownServer").value("public"))
      .andExpect(jsonPath("$.aiProviders[1].id").value("custom-place-0"))
      .andExpect(jsonPath("$.aiProviders[2].id", startsWith("custom-")))
      .andExpect(jsonPath("$.aiProviders[1].model").value("qwen3:8b"))
      .andExpect(jsonPath("$.aiProviders[1].tried").value(false))
      .andExpect(jsonPath("$.aiProviders[1].notice").doesNotExist())
      .andExpect(content().string(not(containsString("127.0.0.1"))))
      .andExpect(content().string(not(containsString("models.invalid"))));
  }

  @Test
  void suggestsRulesWithoutAKeyAndRefusesARequestThatCarriesOne() throws Exception {
    String body = AiJson.MAPPER
      .writeValueAsString(Map.of("providerId", homeId(), "text", "At least 10 characters, one digit."));
    mvc.perform(post(ApiPaths.AI_RULES_SUGGEST).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
      .content(body)).andExpect(status().isOk()).andExpect(jsonPath("$.found").value(true));
    assertThat(CALLS).hasValue(1);
    mvc
      .perform(post(ApiPaths.AI_RULES_SUGGEST).header("Authorization", bearer)
        .header("X-Keynest-AI-Key", "synthetic-key").contentType(MediaType.APPLICATION_JSON).content(body))
      .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("AI_INVALID_REQUEST"));
    mvc.perform(post(ApiPaths.AI_RULES_SUGGEST).header("Authorization", bearer).contentType(MediaType.APPLICATION_JSON)
      .content(body.replace("}", ",\"savedKey\":true}"))).andExpect(status().isBadRequest());
    assertThat(CALLS).hasValue(1);
  }
}
