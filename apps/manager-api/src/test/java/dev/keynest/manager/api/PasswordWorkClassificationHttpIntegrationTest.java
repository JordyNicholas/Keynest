package dev.keynest.manager.api;

import dev.keynest.manager.http.ApiPaths;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.keynest.manager.auth.AuthService;
import dev.keynest.manager.security.PasswordHashingService;
import dev.keynest.manager.security.PasswordHashingService.Kind;
import dev.keynest.manager.security.PasswordHashingService.Work;
import dev.keynest.manager.testing.TestAccounts;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Pins which hashing budget each HTTP entry point draws from (#395): unauthenticated work must be anonymous and
 * carry the controller-resolved client, signed-in work must carry the session owner. Startup work is never
 * requested by a request.
 */
@SpringBootTest(properties = "keynest.rate-limit.enabled=false")
@AutoConfigureMockMvc
class PasswordWorkClassificationHttpIntegrationTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String CLIENT = "198.51.100.23";
  private static final String PASSWORD = "Synthetic account password!42";
  private static final String NEXT = "New synthetic account password!42";

  @Autowired
  MockMvc http;
  @Autowired
  TestAccounts accounts;
  @MockitoSpyBean
  PasswordHashingService hashing;

  private static MockHttpServletRequestBuilder from(MockHttpServletRequestBuilder request) {
    return request.contentType(MediaType.APPLICATION_JSON).with(r -> {
      r.setRemoteAddr(CLIENT);
      return r;
    });
  }

  private List<Work> verifyWork() {
    ArgumentCaptor<Work> work = ArgumentCaptor.forClass(Work.class);
    verify(hashing, atLeastOnce()).verify(work.capture(), anyString(), anyString());
    return work.getAllValues();
  }

  private static void assertAnonymousFromClient(List<Work> work) {
    assertThat(work).isNotEmpty().allSatisfy(item -> {
      assertThat(item.kind()).isEqualTo(Kind.ANONYMOUS);
      assertThat(item.clientBucket()).isEqualTo(CLIENT);
    });
  }

  @Test
  void signInIsAnonymousWorkFromTheResolvedClient() throws Exception {
    AuthService.AuthResponse owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    clearInvocations(hashing);
    http
      .perform(from(post(ApiPaths.AUTH_LOGIN))
        .content(JSON.createObjectNode().put("email", owner.email()).put("password", PASSWORD).toString()))
      .andExpect(status().isOk());
    assertAnonymousFromClient(verifyWork());
  }

  @Test
  void passwordToolsAreAnonymousWorkFromTheResolvedClient() throws Exception {
    clearInvocations(hashing);
    var hashed = http
      .perform(
        from(post(ApiPaths.TOOLS_HASH_PASSWORD)).content(JSON.createObjectNode().put("password", PASSWORD).toString()))
      .andExpect(status().isOk()).andReturn();
    String hash = JSON.readTree(hashed.getResponse().getContentAsByteArray()).path("hash").textValue();
    ArgumentCaptor<Work> hashWork = ArgumentCaptor.forClass(Work.class);
    verify(hashing).hash(hashWork.capture(), anyString());
    assertAnonymousFromClient(hashWork.getAllValues());
    http
      .perform(from(post(ApiPaths.TOOLS_VERIFY_PASSWORD))
        .content(JSON.createObjectNode().put("password", PASSWORD).put("hash", hash).toString()))
      .andExpect(status().isOk()).andExpect(jsonPath("$.valid").value(true));
    assertAnonymousFromClient(verifyWork());
  }

  @Test
  void passwordChangeIsOwnerWorkForTheSessionOwner() throws Exception {
    AuthService.AuthResponse owner = accounts.register(UUID.randomUUID() + "@example.invalid", PASSWORD);
    clearInvocations(hashing);
    http
      .perform(from(post(ApiPaths.AUTH_PASSWORD_CHANGE)).header("Authorization", "Bearer " + owner.token())
        .content(JSON.createObjectNode().put("currentPassword", PASSWORD).put("newPassword", NEXT).toString()))
      .andExpect(status().isOk());
    ArgumentCaptor<Work> verified = ArgumentCaptor.forClass(Work.class);
    ArgumentCaptor<Work> hashed = ArgumentCaptor.forClass(Work.class);
    verify(hashing, atLeastOnce()).verifyAndClear(verified.capture(), any(), anyString());
    verify(hashing, atLeastOnce()).hashAndClear(hashed.capture(), any());
    assertThat(verified.getAllValues()).isNotEmpty().allSatisfy(item -> {
      assertThat(item.kind()).isEqualTo(Kind.OWNER);
      assertThat(item.ownerId()).isEqualTo(owner.userId());
    });
    assertThat(hashed.getAllValues()).isNotEmpty().allSatisfy(item -> {
      assertThat(item.kind()).isEqualTo(Kind.OWNER);
      assertThat(item.ownerId()).isEqualTo(owner.userId());
    });
  }
}
