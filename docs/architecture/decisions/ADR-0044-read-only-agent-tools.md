# ADR 0044 — Read-only agent tools over MCP

## Status

**Proposed** — December 31, 2026 (America/Sao_Paulo). Step 4 of the [AI plan](ADR-0038-ai-plan.md), and the first surface that [ADR-0020](ADR-0020-agent-trust-boundaries.md) allows. This text authorizes no implementation. Each build step changes who can reach Keynest, so each needs the owner's yes before it merges, and nothing is on by default before the independent security review that M3 requires.

It amends ADR-0020 and ADR-0038 as §9 says, once accepted.

## Summary

An owner can connect an AI agent, such as Claude Code, to their Keynest. They approve it in Manager Web, see it on their Account page and disconnect it there. The agent can then ask three questions, and none of them touches the Vault:

1. What are Keynest's built-in password rules?
2. What password rules has a given website published?
3. What can this Keynest do for an agent?

**These tools are groundwork.** Alone they help mostly with code and with changing a password on a listed site. Their value is that they build and prove the parts that step 5 needs before an agent may ever use a login: a named agent, an approval, an end date, a way to disconnect, a record, and public tests that no secret gets out.

## Context

### What Keynest has today

- **Every route has a declared access decision.** `RouteAccessCatalog` lists method, path and handler; anything missing from it is refused ([control](../../security/controls/api-authentication.md)).
- **Two kinds of session,** a bearer token for scripts and a browser cookie. Both can reach the whole Vault, so neither may be given to an agent (ADR-0020).
- **A fixed web address.** `KEYNEST_BROWSER_ORIGIN` holds the one HTTPS address of Manager Web and the API. Keynest never takes its address from a request.
- **A browser can't use a token.** With browser sessions on, a request that carries a token and comes from a web page is refused (ADR-0033 §1).
- **Fresh proof:** the password, plus a code or passkey when two-step sign-in is on (ADR-0029, ADR-0034).
- **Security events** in the database, with the owner's own shown under Recent activity.
- **Data that is already public and pinned in the release:** six built-in policies, password rules for 478 websites and change-password pages for 981, from a list dated December 15, 2026 (ADR-0030). Keynest makes no network call for them.

### What changed in MCP

ADR-0038 names the MCP specification of November 25, 2025. It has been replaced: the current one is [**2026-07-28**](https://modelcontextprotocol.io/specification/2026-07-28/changelog). ADR-0020's [standards spike](../../design/ai-agent/STANDARDS_SPIKE.md) already read that version. What matters here:

| | 2025-11-25 | 2026-07-28 |
| --- | --- | --- |
| Start of a conversation | An `initialize` handshake, and optional server sessions | None. Every request stands alone; `server/discover` is required on the server |
| Request headers | `MCP-Protocol-Version` | Also `Mcp-Method` and `Mcp-Name`, which must match the body |
| How an unknown agent registers | Client ID Metadata Documents, or dynamic registration | The same, with dynamic registration deprecated |
| Mix-up protection | — | The approval answer should name its issuer (`iss`) |

Agents are in between. Claude Code [uses 2026-07-28](https://code.claude.com/docs/en/mcp) with servers that support it. A compatibility site [reports](https://zuplo.com/learn/mcp/compatibility/clients/vs-code.md) that VS Code sends 2025-11-25. So Keynest answers both.

## Decision

### 1. Three tools

| Tool | Input | Answer |
| --- | --- | --- |
| `keynest_builtin_rules` | None | Each built-in policy's ID, its rules in plain words, and a Password Rules string for those the language can express |
| `keynest_website_rules` | `domain`, such as `example.com` | Whether the pinned list has that site, its published rules, its change-password page if listed, and the list's date |
| `keynest_status` | None | Which tools exist, the MCP versions, and fixed statements: this connection can't read the Vault, and no tool takes or returns a secret |

- **Every answer comes from the release, never from an account.** Two owners asking the same question get the same bytes. No tool reads the Vault, the account's own rules, counts, settings, names or dates. A disconnected or expired agent gets no answer at all.
- **No text a person typed** is ever in an answer, so nobody can plant instructions for the agent through Keynest.
- **`domain` is checked before use:** a plain lowercase ASCII host name of at most 253 characters with at least two labels, no scheme, path, port or IP address. It is looked up in memory as `SiteRulesCatalog` does today, never fetched, stored, logged or put in an error. An unlisted site gets "not listed", with no guessed link.
- **No tool takes a password** or checks or generates one (roadmap Phase 10).
- Each tool is marked read-only and answers both as text and as structured data with a fixed schema.

**What `keynest_website_rules` adds to the accepted plan.** ADR-0038 step 4 says "built-in policy rules and capability status only". Website rules are also built in, but the agent supplies the domain. That domain comes from the agent, not from the Vault, and the answer never says whether the owner has a login there. It is question 2 for the owner.

**What the agent's company sees.** Whatever a tool answers goes to the company that runs the agent's model. The approval page says so. For these three tools that is public data, plus the fact that this person uses Keynest and its address.

### 2. One address, inside today's gate

`POST /api/v1/mcp` is an ordinary Keynest controller, not a separate server:

- It joins `RouteAccessCatalog` with a new kind of access, **agent**. Only an agent token opens it. A bearer session, a browser cookie or a `keynest run` token (ADR-0043, designed separately) is refused there, and an agent token is refused on every other route.
- It answers one JSON object per request. No streams, no server sessions, no subscriptions, no `GET`.
- It accepts exactly: `server/discover`, `tools/list` and `tools/call` for 2026-07-28, and `initialize`, `notifications/initialized`, `ping`, `tools/list` and `tools/call` for 2025-11-25. Anything else gets the specification's own error.
- **Checked in order:** size (16 KiB at most), rate limit, token, `Origin`, protocol version, headers against the body, method, tool, input. Unknown input fields are refused.
- A request with an `Origin` header is refused, as for bearer tokens today. **[needs verification]** that no agent we list sends one from its servers.
- **Limits:** 60 requests a minute per connection, counted in the shared database windows (ADR-0027), on top of a limit per network address before the token is checked.

**Why not the official Java library on the server.** [Version 2.2.0](https://github.com/modelcontextprotocol/java-sdk/releases) supports 2026-07-28, but its servers bring their own servlets, which the route catalog can't see, and one for each generation of the protocol. What Keynest needs is a few fixed JSON answers. The library's *client* and the official [conformance suite](https://github.com/modelcontextprotocol/conformance) are used in the tests instead, so the judge of correctness isn't our own code.

### 3. Connecting an agent

MCP's standard way is OAuth: the agent opens a browser, the person approves, and the agent receives a token. Step by step:

1. The owner adds `https://<their Keynest>/api/v1/mcp` in the agent. Its first request has no token, so Keynest answers `401` and points to its metadata.
2. The agent opens `https://<their Keynest>/connect` with its ID, return address, a PKCE challenge, the scope and the resource. **This page is part of Manager Web.** The API stores nothing about a request that nobody has approved.
3. The owner signs in if needed. The page asks the API to check the request, then shows what §4 describes.
4. The owner gives fresh proof and chooses how long: **1, 7 or 30 days**, with 7 chosen.
5. The API creates the connection and a one-time code that lasts 60 seconds, and the page sends the browser to the agent's return address with the code, the agent's `state` and Keynest's issuer.
6. The agent exchanges the code and its PKCE secret for a token at `POST /api/v1/agents/token`.

**The rules, all enforced on the server:**

- **PKCE with S256, always.** A request without it, or with `plain`, is refused.
- **The return address must match** one listed for that agent exactly. For `localhost`, `127.0.0.1` and `[::1]` only the port may differ, as [RFC 9700 §4.1.3](https://www.rfc-editor.org/rfc/rfc9700.html) allows and Claude Code needs. Otherwise it must be `https`. Until the agent and the address are both known to be right, errors stay on the page and never redirect.
- **The resource must be exactly this Keynest's MCP address,** at approval, at the exchange and at each call.
- **The code works once.** A second use deletes the connection, because it means someone copied the code.
- **One scope,** `keynest:public-rules`. Asking for any other is refused.
- **No secret for the agent itself.** Agents on a computer can't keep one, so none is issued or accepted.

**The token** is 32 random bytes with the prefix `kna_`. The database holds only its SHA-256 digest, as for sessions. It isn't a JWT, so there is no signing key to protect, and every call reads the connection fresh: disconnecting works on the next request.

**There is no refresh token.** The token lasts as long as the connection. The MCP specification says short-lived tokens *should* be used. The usual reason is that a stolen token can't be recalled, and here it can be, at once. It also reads nothing private. The alternative, an hourly token plus a rotating refresh token, adds a second long-lived credential in the same file on the same computer. Step 5 decides this again for tokens that can use a login, and must not inherit it.

### 4. What the owner sees

**The approval page:**

> **Connect Claude Code to Keynest?**
> An app on this computer says it is Claude Code. Keynest can't prove that. Continue only if you just started this.
> **It can** read Keynest's built-in password rules, look up websites' published rules, and see what this Keynest offers agents.
> **It can't** see your Vault: no passwords, names, addresses, usernames or counts.
> What it reads goes to the company that runs its AI model.
> Sends you back to: `localhost`

- The name comes from Keynest's own list, or is the one the owner typed, never one the agent sends. The return address's host is always shown.
- For an address on this computer, the page adds the warning above, because any program can claim to be Claude Code. For a website it says "claude.ai will be connected".
- **Fresh proof** is the password, plus a code or passkey when two-step sign-in is on, with the same limits on wrong answers as the reveal unlock (ADR-0033 §2). Recovery codes aren't taken. With **Passkey required** on, neither are authenticator codes. It is more than public data needs. It makes a stolen session unable to connect an agent, and it is the ceremony step 5 will rely on.
- **Cancel** returns `access_denied` to the agent.

**Account → Connected agents** lists each connection: the name, when it was approved, when it ends and the day it was last used, with **Disconnect**. Disconnecting needs no password, because it only takes access away.

**A connection also ends** at its end date, on a password change, on "sign out everywhere", when the account is deleted, and after a restored database backup (the script `invalidate-restored-authority.sql` deletes all of them). Turning the feature off refuses every call and deletes all connections at the next start, as turning browser sessions off does today.

### 5. Which agents

The owner chooses the agent, as they choose the AI provider ([ADR-0042](ADR-0042-any-ai-provider.md) §1).

- **Known agents,** each an entry in code: name, client ID and return addresses, copied from the document the agent's maker publishes. The first is Claude Code, from [its document](https://claude.ai/oauth/claude-code-client-metadata) as read on December 31, 2026. Others are added in small PRs once their document has been read.
- **Any other agent,** added by the owner on the Account page with a name and a return address. Keynest gives back a client ID to paste into the agent. Claude Code, VS Code and claude.ai's custom connectors all accept one ([Claude](https://claude.com/docs/connectors/building/authentication), [VS Code](https://zuplo.com/learn/mcp/compatibility/clients/vs-code.md)). It works for that owner only. At most 10 per owner.

**Keynest never downloads an agent's document.** The specification lets an agent send the address of its document, for the server to fetch. That would let anyone make Keynest's server call an address they choose, which ADR-0019 and IDEA-R05 rule out. Keynest accepts such an ID only when it is on the list, and otherwise the page explains how to add the agent by hand. The cost: when a maker changes its return address, that agent stops connecting until the list is updated, and adding it by hand still works.

Dynamic registration isn't offered. It is deprecated, and it lets anyone fill the database.

### 6. Our own small approval code, not an authorization server

ADR-0020 says to select "a maintained authorization server". Having looked at how the approval would work here, the maintainer suggests changing that. It is question 1 for the owner.

| | Keynest's own, only what §3 lists (**suggested**) | Spring Security's authorization server | A separate server such as Keycloak |
| --- | --- | --- | --- |
| What runs | One page, one exchange route, two metadata documents | A general OAuth server inside Keynest, with most of it switched off | A second product to install, secure and update |
| Fits Keynest's approval | Yes. Same sign-in, same fresh proof, same page style | Partly. Its approval step expects Spring's own sign-in | No. It has its own accounts and approval page |
| Fits the route catalog | Yes | No. It answers in filters before the catalog's handler check | Outside it |
| Tokens stored as digests | Yes | Only with our own storage code | Its own way |
| Checks we'd still write | All of §3 | Resource, `localhost` ports, the agent list | The token check and the agent list |
| New packages | None | Several, including a JWT library that isn't needed | None in Keynest |
| **Main risk** | **A mistake in our own code** | A mistake in fitting it, and a wider surface | More to run than Keynest itself |

General advice is not to write one's own OAuth server, and that is right for a general one. Most known holes are in the parts left out here: open registration, loose return addresses, optional PKCE, `plain`, refresh tokens, signed tokens, client secrets, several scopes. What remains is one hash comparison and a list of equality checks, each with its own refusal test. The Spring column rests on its [documentation](https://docs.spring.io/spring-security/reference/7.0/servlet/oauth2/authorization-server/protocol-endpoints.html), not on a trial.

**What limits the damage if we get it wrong:** in this step the prize is public data. The code is reviewed by the review agent, tested by the conformance suite and the official client, and must pass the independent security review **before step 5 lets it guard anything private.** If that review prefers a maintained server, only this section changes: the tools, the page and the list stay.

### 7. Storage and records

- **`agent_connections`:** ID, owner, agent ID, name, scope, the code's digest with its 60-second end and PKCE challenge, the token's digest, approved, end, and last-used day. At most 10 live ones per owner. Deleted when they end. **`agent_clients`:** the agents an owner added by hand. Both go with the account.
- **Not in `.keynest` exports.** Agent names are shown only to their owner.
- **Events:** `AGENT_APPROVE`, `AGENT_CONNECT` (the exchange), `AGENT_DISCONNECT` and `AGENT_CALL`, with the owner, the connection's ID, the outcome and, for a call, which of the three tools. Never the domain, the input, the answer, a token or a code. The first three show under Recent activity. Calls don't, so that many calls can't push a reveal off the list.
- Approving and disconnecting write their event in the same transaction. If it can't be written, the approval fails.

### 8. Turning it on

`KEYNEST_AGENT_TOOLS_ENABLED`, `false` by default. It needs browser sessions and `KEYNEST_BROWSER_ORIGIN`; without them Keynest doesn't start and says why. With it off, the routes answer `404`, the page says the feature is off, and Account shows nothing new.

**The proxy must pass two more addresses to the API,** because agents look for them at the root of the site:

- `/.well-known/oauth-protected-resource/api/v1/mcp`
- `/.well-known/oauth-authorization-server`

Today every documented setup passes only `/api/v1`, and Manager Web answers anything else with its own page, which an agent can't read. The guide, `vercel_proxy_config.py` and the ingress checker change with the build. On the owner's test site it is one more routing rule.

**Where it works.** An agent on the owner's computer reaches any Keynest that computer can open over HTTPS. A hosted agent, such as claude.ai in a browser, reaches only a Keynest on the public internet. A plain `http://localhost` setup can't use it, as it can't use browser sessions.

### 9. What this amends

| Rule today | Amendment |
| --- | --- |
| ADR-0020: select a maintained authorization server before implementation | §6: Keynest's own, limited to §3, with an independent review before step 5 uses it |
| ADR-0020: no user URLs in the first tools | Still none from a user. An agent may ask about a domain it names, answered from the pinned list only (§1) |
| ADR-0020: choose client profile, resource address, scopes, lifetimes, approval page and proof, records, first tools and refusals before implementation | Chosen in §1 to §7 |
| ADR-0038 step 4: the MCP specification of 2025-11-25 | 2026-07-28, answering 2025-11-25 as well |
| ADR-0038 step 4: "built-in policy rules and capability status only" | Adds the pinned website rules, if the owner agrees |

Unchanged: no Vault values, names, addresses, usernames or counts to an agent; no write tool; an AI provider key is never an agent's identity, and a saved key is never used by one (ADR-0041).

### 10. What step 5 can build on

Step 5, a login for one task with the owner's approval, needs its own ADR. This one leaves it: the connection as the agent's identity, the approval page, the record and Disconnect. It must decide for itself: one approval per task and not per connection, two-step sign-in as a requirement, short tokens, and how a secret reaches a program without reaching the model, which ADR-0043's `keynest run` is about.

## Build order

| Step | What | What changes for security |
| --- | --- | --- |
| 1 | **API:** the agent kind of access, the MCP route with its tools, checking, approving and exchanging, storage, events, the switch and the public tests | The first credential that isn't a person's session, and a new public exchange route. One migration. Off by default |
| 2 | **Manager Web:** the approval page, Connected agents and adding an agent by hand | A new page that sends the browser to another address |
| 3 | **Guides:** connecting an agent, the operator page with proxy examples, the API reference, the threat model | None |

It comes after `keynest run` in the plan's order, and nothing in it depends on that work. Turning the switch off undoes it. A release without it ignores the two tables.

**Checked by hand before step 2 merges:** Claude Code connected to the test site, by the owner. Nobody can test other agents yet, and the guide says which were tried.

## Tests

The security tests live together under one name, run in CI and are described in a public page, so that anyone can run them. The market research found no product that publishes such tests.

- **Nothing private gets out.** A seeded account holds marked values in every field: passwords, names, addresses, usernames, notes, its own rules, a saved AI key. Every tool, error, header, log line and event, in normal and TRACE logging, is searched for each value, plain, Base64, hex, URL-encoded and reversed. Two owners get byte-identical answers.
- **Tokens stay in their lane.** Each kind of credential against each route in the catalog: an agent token opens one route, and nothing else opens that one. Missing, wrong, expired, disconnected, two at once, in the address, with a cookie.
- **Approval.** No or `plain` PKCE; wrong secret; code reused, late, or used by another agent; return address with another host, path, scheme, user name, extra dot or encoded slash; wrong resource or scope; repeated parameters; a stolen session without fresh proof; approving twice at once; an approval page opened by an attacker's link.
- **Endings.** Each way in §4, including between approval and exchange, and on two API instances.
- **Input.** Oversized, deeply nested, duplicate keys, unknown fields, headers that disagree with the body, domains with Unicode, spaces, IP addresses and 254 characters, and a password sent as a domain, which appears nowhere.
- **Hostile words.** Agent names and list entries with markup or instructions are shown as text.
- **Off means off:** no route, no page, no row.
- **Interoperability:** the conformance suite's server scenarios for both versions, and the official Java client, connecting for real. **[needs verification]** which of the suite's scenarios apply to a server with only tools.
- **Core unaffected:** the existing suites pass with the switch on and off.

## What risk is left

- **A program can pretend to be Claude Code** on the owner's computer. Keynest says it can't tell. It would get public rules.
- **An attacker can send an approval link.** With a hosted agent, an owner who approves it could connect the *attacker's* agent account. Here that gives the attacker public data. Step 5 must close this before a login is at stake.
- **Whoever copies the agent's file** can ask the same three questions until the end date or Disconnect.
- **The agent's company** learns that this person uses Keynest, and where.
- **Our own approval code** may have a flaw that tests and review missed (§6).
- **A busy or hostile agent** costs database reads, up to the limits.

**Threat model, when built:** T16 stops saying that the agent runtime is deferred. A new row covers agent connections: a false agent, a stolen token, a tricked approval and secrets in answers. The owner rates it with step 1.

## Alternatives refused

- **A token the owner pastes into the agent.** Simplest, and most agents on a computer accept it. It has no approval, no agent name to show or record, and teaches people to paste credentials into AI tools. Hosted agents mostly can't use it.
- **No sign-in at all,** since the data is public. ADR-0020 requires it, and the connection is the point of this step.
- **A small program on the owner's computer** that speaks to the agent directly. It would need a credential of its own on that computer, and an install.
- **Tools that check or generate a password.** The password would be in the model's context.
- **A summary of the Vault's health** (IDEA-016). It would be the most useful tool here. Counts say something about the Vault, and ADR-0038 step 4 excludes them. It needs a new owner decision.

## Questions for the owner, with the maintainer's suggestions

1. **May Keynest use its own small approval code** (§6), with the independent review required before it ever guards a login? Suggestion: yes.
2. **May agents look up websites' published rules** (§1)? Suggestion: yes. It is what makes the tools useful now, and the answer says nothing about you.
3. **Accept the design, built in the three steps above?** Suggestion: yes. [The ranked list](../../design/ai/next-features.md) suggests building another feature first, because this one is groundwork.

## References

- [ADR-0019](ADR-0019-ai-egress-boundaries.md), [ADR-0020](ADR-0020-agent-trust-boundaries.md), [ADR-0027](ADR-0027-shared-security-state.md), [ADR-0030](ADR-0030-policy-interoperability.md), [ADR-0033](ADR-0033-open-security-risks.md), [ADR-0038](ADR-0038-ai-plan.md), [ADR-0041](ADR-0041-saved-ai-keys.md), [ADR-0042](ADR-0042-any-ai-provider.md).
- MCP 2026-07-28: [authorization](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization), [client registration](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization/client-registration), [security considerations](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization/security-considerations), [HTTP transport](https://modelcontextprotocol.io/specification/2026-07-28/basic/transports/streamable-http).
- [RFC 9700](https://www.rfc-editor.org/rfc/rfc9700.html) (OAuth security), [RFC 8707](https://www.rfc-editor.org/rfc/rfc8707.html) (resource), [RFC 9728](https://www.rfc-editor.org/rfc/rfc9728.html) (resource metadata), [RFC 9207](https://www.rfc-editor.org/rfc/rfc9207.html) (issuer).
- Pages were read on December 31, 2026, some from copies stored up to three months earlier. They are read again when each step is built.
