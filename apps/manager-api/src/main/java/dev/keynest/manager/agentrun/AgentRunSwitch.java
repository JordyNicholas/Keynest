package dev.keynest.manager.agentrun;

import dev.keynest.manager.agent.AgentAddresses;
import dev.keynest.manager.auth.secondfactor.PasskeySettings;
import dev.keynest.manager.config.AgentRunProperties;
import org.springframework.stereotype.Component;

/**
 * Whether agent runs are on (ADR-0047 §9). Keynest refuses to start with them on when something they need is off, or when
 * the operator hasn't typed the sentence that says what they may be used with until a person outside the project has
 * reviewed them.
 */
@Component
public final class AgentRunSwitch {
  private final boolean enabled;

  AgentRunSwitch(AgentRunProperties properties, AgentAddresses agents, PasskeySettings passkeys) {
    enabled = properties.isEnabled();
    if (!enabled)
      return;
    if (!agents.enabled() || !passkeys.enabled())
      throw new IllegalStateException("keynest.agent-runs.enabled (KEYNEST_AGENT_RUNS_ENABLED) needs agent tools "
        + "(KEYNEST_AGENT_TOOLS_ENABLED), browser sessions and a KEYNEST_BROWSER_ORIGIN that passkeys work on");
    if (!AgentRunProperties.MADE_UP_LOGINS_ONLY.equals(properties.getUnreviewed()))
      throw new IllegalStateException("keynest.agent-runs.enabled (KEYNEST_AGENT_RUNS_ENABLED) has had no independent "
        + "security review yet. To try it with made-up logins only, never with a real one, also set "
        + "KEYNEST_AGENT_RUNS_UNREVIEWED=" + AgentRunProperties.MADE_UP_LOGINS_ONLY);
  }

  public boolean enabled() {
    return enabled;
  }
}
