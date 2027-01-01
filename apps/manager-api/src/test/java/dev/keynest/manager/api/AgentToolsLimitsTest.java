package dev.keynest.manager.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import dev.keynest.manager.http.ApiPaths;
import dev.keynest.manager.limits.RateLimitWindows;
import jakarta.servlet.ServletInputStream;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.DelegatingServletInputStream;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;

/** How often agents may ask (ADR-0044 §2): per connection, per owner over all their agents, and per network address. */
@SpringBootTest(properties = {"keynest.rate-limit.enabled=true", "keynest.browser-session.enabled=true",
  "keynest.browser-session.origin=https://keynest.example", "keynest.agent-tools.enabled=true",
  "spring.datasource.url=jdbc:h2:mem:agent-tools-limits;MODE=PostgreSQL;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc
class AgentToolsLimitsTest {
  @Autowired
  MockMvc http;
  @Autowired
  JdbcTemplate jdbc;
  @Autowired
  AgentMcpController mcp;
  @MockitoSpyBean
  RateLimitWindows windows;

  @Test
  void aConnectionAnOwnerAndAnAddressEachHaveTheirLimit() throws Exception {
    UUID owner = owner();
    String first = connection(owner);
    String second = connection(owner);
    String third = connection(owner);
    assertThat(answered(first, "10.81.0.1", 80)).isBetween(60, 80);
    // A window can end in between, but not twice: one of the next 121 is refused.
    MockHttpServletResponse limited = ask(first, "10.81.0.1");
    for (int i = 0; i < 120 && limited.getStatus() == 200; i++)
      limited = ask(first, "10.81.0.1");
    assertThat(limited.getStatus()).isEqualTo(429);
    assertThat(limited.getHeader("Retry-After")).isEqualTo("60");
    // Two more agents of the same owner don't get 60 each: the owner has 120 a minute over all of them.
    assertThat(answered(second, "10.81.0.2", 70) + answered(third, "10.81.0.3", 70)).isLessThan(130);
    // Another owner isn't affected.
    assertThat(answered(connection(owner()), "10.81.0.4", 10)).isEqualTo(10);
    // Unknown tokens count against the address before any is looked up.
    int refused = 0;
    for (int i = 0; i < 620; i++)
      if (ask("kna_" + "A".repeat(43), "10.81.0.5").getStatus() == 429)
        refused++;
    assertThat(refused).isPositive();
  }

  /** The routes that aren't the MCP address have the limit of every other route, 30 a minute for each address. */
  @Test
  void theExchangeHasTheOrdinaryLimit() throws Exception {
    int answered = 0;
    for (int i = 0; i < 61; i++) {
      var answer = http.perform(post(ApiPaths.AGENTS_TOKEN).with(request -> {
        request.setRemoteAddr("10.81.0.8");
        return request;
      }).contentType("application/x-www-form-urlencoded").content("grant_type=authorization_code")).andReturn()
        .getResponse();
      assertThat(answer.getStatus()).isIn(400, 429);
      if (answer.getStatus() == 400)
        answered++;
    }
    // A minute can end in between, but not twice.
    assertThat(answered).isBetween(30, 60);
  }

  /** Ten calls are being worked on. The eleventh waits for no one: it is told to come back. */
  @Test
  void anInstanceWorksOnTenCallsAtOnce() throws Exception {
    String token = connection(owner());
    var running = (Semaphore) ReflectionTestUtils.getField(mcp, "running");
    assertThat(running.availablePermits()).isEqualTo(10);
    running.acquire(10);
    try {
      var refused = ask(token, "10.81.0.6");
      assertThat(refused.getStatus()).isEqualTo(429);
      assertThat(refused.getHeader("Retry-After")).isEqualTo("1");
    } finally {
      running.release(10);
    }
    assertThat(ask(token, "10.81.0.6").getStatus()).isEqualTo(200);
    assertThat(running.availablePermits()).isEqualTo(10);
  }

  /** An agent that sends its request slowly holds no place that another owner's agent needs. */
  @Test
  void aRequestThatIsStillArrivingHoldsNoPlace() throws Exception {
    String token = connection(owner());
    var running = (Semaphore) ReflectionTestUtils.getField(mcp, "running");
    var whileReading = new AtomicInteger(-1);
    var request = new MockHttpServletRequest("POST", ApiPaths.MCP) {
      @Override
      public ServletInputStream getInputStream() {
        whileReading.set(running.availablePermits());
        return new DelegatingServletInputStream(new ByteArrayInputStream("{}".getBytes(StandardCharsets.UTF_8)));
      }
    };
    request.setContentType("application/json");
    mcp.answer(request);
    assertThat(whileReading).hasValue(10);
    assertThat(token).isNotEmpty();
  }

  @Test
  void nothingIsAnsweredWhenTheLimitsCannotBeChecked() throws Exception {
    String token = connection(owner());
    doReturn(RateLimitWindows.Outcome.UNAVAILABLE).when(windows).hit(eq("agent-owner"), anyString(), anyInt());
    var refused = ask(token, "10.81.0.7");
    assertThat(refused.getStatus()).isEqualTo(503);
    assertThat(refused.getHeader("Retry-After")).isEqualTo("1");
  }

  private int answered(String token, String address, int asked) throws Exception {
    int answered = 0;
    for (int i = 0; i < asked; i++)
      if (ask(token, address).getStatus() == 200)
        answered++;
    return answered;
  }

  private MockHttpServletResponse ask(String token, String address) throws Exception {
    return http.perform(post(ApiPaths.MCP).with(request -> {
      request.setRemoteAddr(address);
      return request;
    }).contentType("application/json").header("Authorization", "Bearer " + token)
      .header("MCP-Protocol-Version", "2025-11-25").content("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}"))
      .andReturn().getResponse();
  }

  private UUID owner() {
    UUID owner = UUID.randomUUID();
    jdbc.update("INSERT INTO users (id,email,password_hash,created_at,legacy_access_granted) VALUES (?,?,'x',?,TRUE)",
      owner, owner + "@example.invalid", OffsetDateTime.now(ZoneOffset.UTC));
    return owner;
  }

  private String connection(UUID owner) throws Exception {
    String token = "kna_" + (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "").substring(0, 43);
    var now = OffsetDateTime.now(ZoneOffset.UTC);
    jdbc.update("INSERT INTO agent_connections (id, owner_id, client_id, name, scope, resource, return_address, "
      + "approved_at, expires_at, code_expires_at, exchanged_at, token_digest) VALUES (?,?,?,'n','s',?,'a',?,?,?,?,?)",
      UUID.randomUUID(), owner, "https://claude.ai/oauth/claude-code-client-metadata",
      "https://keynest.example/api/v1/mcp", now, now.plusDays(7), now, now,
      MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII)));
    return token;
  }
}
