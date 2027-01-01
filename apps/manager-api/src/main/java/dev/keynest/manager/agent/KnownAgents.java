package dev.keynest.manager.agent;

import java.util.List;
import java.util.Optional;

/**
 * Agents that Keynest knows by the document their maker publishes (ADR-0044 §5). A person read each document and copied
 * it here; Keynest never downloads one. Add an agent in its own reviewed change, with the date its document was read.
 */
final class KnownAgents {
  /** An agent's ID is the address of its document. */
  record KnownAgent(String clientId, String name, List<ReturnAddress> returnAddresses) {
    KnownAgent {
      returnAddresses = List.copyOf(returnAddresses);
    }
  }

  private static final List<KnownAgent> ALL = List.of(
    // Read on December 31, 2026.
    agent("https://claude.ai/oauth/claude-code-client-metadata", "Claude Code", "http://localhost/callback",
      "http://127.0.0.1/callback"));

  private KnownAgents() {
  }

  static Optional<KnownAgent> find(String clientId) {
    return ALL.stream().filter(agent -> agent.clientId().equals(clientId)).findFirst();
  }

  static List<String> ids() {
    return ALL.stream().map(KnownAgent::clientId).toList();
  }

  private static KnownAgent agent(String clientId, String name, String... addresses) {
    return new KnownAgent(clientId, name,
      java.util.Arrays.stream(addresses).map(address -> ReturnAddress.parse(address).orElseThrow()).toList());
  }
}
