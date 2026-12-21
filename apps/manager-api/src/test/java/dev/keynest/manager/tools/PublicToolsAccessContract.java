package dev.keynest.manager.tools;

import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.testing.TestAccounts;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.List;
import java.util.UUID;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * ADR-0033 §5 (T10): {@code KEYNEST_PUBLIC_TOOLS} decides who may use the tools that take or return a password. The
 * policy and health routes are never affected. Each subclass runs this against one setting.
 */
abstract class PublicToolsAccessContract {

  @Autowired
  MockMvc mvc;

  @Autowired
  TestAccounts accounts;

  /** What an anonymous caller gets from a guarded tool: 200 for on, 401 for signed-in, 404 for off. */
  abstract int anonymous();

  /** What a signed-in owner gets: 200 for on and signed-in, 404 for off. */
  abstract int signedIn();

  private static List<MockHttpServletRequestBuilder> guarded() {
    return List.of(
      post(ApiPaths.TOOLS_VALIDATE)
        .contentType(MediaType.APPLICATION_JSON).content("{\"password\":\"NotARealPassword!42\"}"),
      post(ApiPaths.TOOLS_GENERATE),
      post(ApiPaths.TOOLS_HASH_PASSWORD).contentType(MediaType.APPLICATION_JSON)
        .content("{\"password\":\"NotARealPassword!42\"}"),
      post(ApiPaths.TOOLS_VERIFY_PASSWORD).contentType(MediaType.APPLICATION_JSON).content(
        "{\"password\":\"NotARealPassword!42\",\"hash\":\"$argon2id$v=19$m=65536,t=3,p=1$c29tZXNhbHQ$aGFzaA\"}"),
      // The development demo, on in the test profile.
      post(ApiPaths.TOOLS_SEAL).contentType(MediaType.APPLICATION_JSON).content("{\"plaintext\":\"demo text\"}"));
  }

  @Test
  void anonymousCallers() throws Exception {
    for (MockHttpServletRequestBuilder request : guarded())
      mvc.perform(request).andExpect(status().is(anonymous()));
  }

  @Test
  void signedInOwners() throws Exception {
    String token = accounts
      .register("tools-" + UUID.randomUUID() + "@example.invalid", "Synthetic master passphrase!42").token();
    for (MockHttpServletRequestBuilder request : guarded())
      mvc.perform(request.header("Authorization", "Bearer " + token)).andExpect(status().is(signedIn()));
  }

  @Test
  void aBrowserCookieCountsOnlyWithItsCsrfHeader() throws Exception {
    // Without the CSRF header a cookie is no credential, so the caller is anonymous.
    mvc.perform(post(ApiPaths.TOOLS_GENERATE).cookie(new Cookie("__Host-keynest-session", "A".repeat(43))))
      .andExpect(status().is(anonymous()));
  }

  @Test
  void healthAndPolicyStayOpen() throws Exception {
    mvc.perform(get(ApiPaths.TOOLS_HEALTH)).andExpect(status().isOk());
    mvc.perform(get(ApiPaths.TOOLS_POLICY)).andExpect(status().isOk());
  }
}
