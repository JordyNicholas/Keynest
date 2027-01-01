package dev.keynest.manager.agent;

import java.util.UUID;

/** The connected agent behind a request: only identities, never a token, and never an owner's authority. */
public record AgentCaller(UUID connectionId, UUID ownerId) {
}
