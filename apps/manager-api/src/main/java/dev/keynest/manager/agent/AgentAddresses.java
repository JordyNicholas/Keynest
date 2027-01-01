package dev.keynest.manager.agent;

import dev.keynest.manager.config.AgentToolsProperties;
import dev.keynest.manager.config.BrowserSessionProperties;
import org.springframework.stereotype.Component;

/**
 * Whether agent tools are on, and the fixed addresses agents see. They come only from the operator's
 * {@code KEYNEST_BROWSER_ORIGIN}, never from a request (ADR-0044 §3). The browser session configuration refuses to start
 * unless that origin is one canonical HTTPS origin.
 */
@Component
public final class AgentAddresses {
  /** The one scope: public password rules. */
  public static final String SCOPE = "keynest:public-rules";
  /** Paths under the origin; the same values as {@code ApiPaths}, which use cases may not import. */
  static final String MCP_PATH = "/api/v1/mcp";
  static final String CONNECT_PATH = "/connect";

  private final boolean enabled;
  private final String origin;

  public AgentAddresses(AgentToolsProperties properties, BrowserSessionProperties browser) {
    if (properties.isEnabled() && (!browser.isEnabled() || browser.getOrigin().isBlank()))
      throw new IllegalStateException(
        "keynest.agent-tools.enabled (KEYNEST_AGENT_TOOLS_ENABLED) needs browser sessions "
          + "and keynest.browser-session.origin (KEYNEST_BROWSER_ORIGIN)");
    this.enabled = properties.isEnabled();
    this.origin = browser.getOrigin();
  }

  public boolean enabled() {
    return enabled;
  }

  /** Who answers an approval: this Keynest. */
  public String issuer() {
    return origin;
  }

  /** The exact address a token is for. */
  public String resource() {
    return origin + MCP_PATH;
  }

  public String connectPage() {
    return origin + CONNECT_PATH;
  }

  public String at(String path) {
    return origin + path;
  }
}
