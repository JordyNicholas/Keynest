# ADR 0044 — Read-only agent tools over MCP

## Status

**Accepted** — December 31, 2026 (America/Sao_Paulo; #622, owner decision D44). Step 4 of the [AI plan](ADR-0038-ai-plan.md), and the first surface that [ADR-0020](ADR-0020-agent-trust-boundaries.md) allows. All three build steps are built: the API, the approval page with Connected agents, and the guides for [owners](../../manager/account.md#connected-agents), [operators](../../operators/agent-tools.md) and [the API](../../api/agent-tools.md). It is off by default. Each build step changes who can reach Keynest, so each needs the owner's yes before it merges, and nothing is on by default before the independent security review that M3 requires.

It amends [ADR-0020](ADR-0020-agent-trust-boundaries.md), [ADR-0027](ADR-0027-shared-security-state.md) and [ADR-0038](ADR-0038-ai-plan.md) as §9 says.

**Owner decision, December 31, 2026 (D44).** The maintainer put three numbered decisions to the owner. The second was to accept and merge this design: an agent could ask Keynest for password rules, never for anything in the Vault, and Keynest would use its own small approval code, with an independent security review before it guards a login. The owner answered: "Yes to all three". That short question didn't spell out that agents may look up websites' published rules (§1). The design did, and the owner was told so in a message of its own right after the answer. The owner can still take that part out.

**Amended by [ADR-0047](ADR-0047-agent-access-you-approve.md) (owner decision D48, January 2, 2027), once it is built.** Three more tools let an agent ask for a run of a task the owner allowed, and see how it ended. Their answers hold task names the owner typed for agents, and one of them creates a request. Asking is a permission the owner adds to a connection in Manager Web, only for an agent on a computer. The independent review comes before the first real login, no longer before step 5 uses the approval code at all (§6, §9): building and trying with made-up logins comes first.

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
- **`domain` is checked before use:** a plain lowercase ASCII host name of at most 253 characters with at least two labels, no scheme, path, port or IP address. It is looked up in memory, never fetched, stored, logged or put in an error. The rules can come from a listed parent domain, as for Vault items today, and the answer names the one that matched. The change-password page never does, apart from a leading `www.`, which is dropped as today, because the list has shared parents such as `gov.br`. Today's lookup also guesses a link for sites that aren't listed; this tool needs its own lookup that says "not listed" instead.
- **No tool takes a password** or checks or generates one (roadmap Phase 10).
- Each tool is marked read-only and answers both as text and as structured data with a fixed schema.

**What `keynest_website_rules` adds to the accepted plan.** ADR-0038 step 4 says "built-in policy rules and capability status only". Website rules are also built in, but the agent supplies the domain. That domain comes from the agent, not from the Vault, and the answer never says whether the owner has a login there. It is part of the accepted design; see the note under Status.

**What the agent's company sees.** Whatever a tool answers goes to the company that runs the agent's model. The approval page says so. For these three tools that is public data, plus the fact that this person uses Keynest and its address.

### 2. One address, inside today's gate

`POST /api/v1/mcp` is an ordinary Keynest controller, not a separate server. `RouteAccessCatalog` gets a new kind of access, **agent**, and every new route is in it:

| Route | Who can use it |
| --- | --- |
| `POST /api/v1/mcp` | An agent token only |
| `GET /api/v1/mcp/metadata` and `GET /.well-known/oauth-authorization-server` | Anyone: two fixed documents (§3) |
| `POST /api/v1/agents/token` | Anyone with a valid one-time code and its secret |
| `POST /api/v1/agents/revoke` | Anyone with an agent token, which it ends |
| Under `/api/v1/account/agents`: list, check a request, approve, disconnect, add an agent by hand, remove one | The owner's browser session, with the CSRF check. A bearer session may only list and disconnect |

- **Credentials don't mix.** A bearer session, a browser cookie or a `keynest run` token is refused at the MCP address. An agent token is refused wherever an owner is needed. On public routes it is ignored, and on the tool routes that take an optional owner it is refused, as any unknown token is today. So it opens nothing that an anonymous caller couldn't. (`keynest run` and its tokens are designed separately, in ADR-0043 (#620).)
- It answers each request with one JSON object. No streams, no server sessions, no subscriptions. `GET` and `DELETE` answer `405`, decided before the token check, because older agents try `GET` first and would read a `401` as a refused token.
- **Two generations, told apart by the request.** An `initialize` request, or the header `MCP-Protocol-Version: 2025-11-25`, means the older one. Everything else is judged as 2026-07-28.
  - 2026-07-28: `server/discover`, `tools/list` and `tools/call`.
  - 2025-11-25: `initialize`, which needs no version header and always answers `2025-11-25`, whatever version was asked for; `notifications/initialized` and any other notification, answered `202` with no body and otherwise ignored; `ping`, `tools/list` and `tools/call`.
- **Which refusal wins,** when several apply: feature off, size (16 KiB at most), web page, the limit per network address, two credentials at once, token, the other limits, protocol version, headers against the body, method, tool, input. A foreign `Origin` may be refused even earlier, by today's CORS filter.
- **A request from a web page is refused,** with or without a token: any `Origin` or `Sec-Fetch-Site` header, the rule that bearer tokens have today. **[needs verification]** that neither hosted agents nor desktop agents built on a browser engine send one, here and at the exchange and revoke routes.
- **Tool input with an unknown field is refused.** The protocol's own `_meta` block, which carries the agent's name and tracing fields, is read only for the version and never logged.

**Limits.** Today's rate limiter has one number for all routes, 30 a minute by default, counted per route and network address. Agents need more, and hosted agents share their company's addresses, so the build teaches it a number per purpose and a key other than the address:

| Counted per | Limit |
| --- | --- |
| Network address, before the token is checked | 300 a minute |
| Connection | 60 a minute |
| Owner, all connections together | 120 a minute |
| API instance | 10 calls at once, counted once a request has arrived whole, so an agent that sends slowly holds no place |
| Network address, at the exchange and revoke routes and each owner route that changes or checks something | 30 a minute, as today |
| Owner, wrong answers when approving | 5, then closed (§4) |

**Refusals.** Each is fixed text, with nothing from the request in it. The protocol asks for two exceptions: the request's own ID, and for an unknown version the version asked for, which Keynest repeats only when it looks like a date:

| When | Answer |
| --- | --- |
| Feature off | `404` on every new route, decided before the token check. Unknown `/api` addresses answer `401` today, so this is a rule of its own |
| Too large | `413`; a wrong content type at the MCP address is `415` |
| From a web page | `403` |
| A cookie and a token together | `400`, as today |
| No token, or one that is wrong, expired or disconnected | `401` with `WWW-Authenticate`, naming the metadata address and the scope. All look the same |
| A wrong password, code or passkey when approving | `403` with a code of its own, as for saved AI keys |
| Already 10 connections, or 10 agents added by hand | `409`; the page says to remove one first |
| Approving closed after five wrong answers | `403` with a code of its own; the page says to sign in again |
| Over a limit | `429` with `Retry-After`; `503` if the limits can't be checked |
| 2026-07-28: missing or mismatched headers; unknown version; unknown method | `400` with `-32020`; `400` with `-32022` and the supported versions; `404` with `-32601`. A request without the protocol's required `_meta` fields is `400` with `-32602` |
| 2025-11-25: unknown method | `200` with `-32601` |
| Unknown tool, or a request that isn't a tool call | `400` with `-32602` for 2026-07-28, `200` with `-32602` for 2025-11-25. **[needs verification]** against the conformance suite |
| Input that a tool refuses, such as an extra field or a domain that isn't a plain host name | A tool answer marked as an error, as both versions ask, so the agent can correct itself |
| A bad exchange | `400` with OAuth's own codes: `invalid_grant`, `invalid_request`, `invalid_client`, `invalid_target`, and `unsupported_grant_type` for anything but the one-time code, such as a refresh |
| Revoking an unknown or ended token | `200`, as for a live one, so the route tells nobody whether a token exists |
| A bad approval request | §3 |

**Why not the official Java library on the server.** [Version 2.2.0](https://github.com/modelcontextprotocol/java-sdk/releases) supports 2026-07-28, but its servers bring their own servlets, which the route catalog can't see, and one for each generation of the protocol. What Keynest needs is a few fixed JSON answers. The library's *client* and the official [conformance suite](https://github.com/modelcontextprotocol/conformance) are used in the tests instead, so the judge of correctness isn't our own code.

### 3. Connecting an agent

MCP's standard way is OAuth: the agent opens a browser, the person approves, and the agent receives a token. Four of its words are used below:

- **PKCE:** the agent makes up a secret, sends only its hash when it asks, and shows the secret when it collects the token. A stolen code is useless without it.
- **Resource:** the exact address the token is for.
- **Scope:** what the token allows.
- **Issuer:** who gave the answer, so an agent connected to several servers can't mix them up.

Step by step:

1. The owner adds `https://<their Keynest>/api/v1/mcp` in the agent. Its first request has no token, so Keynest answers `401` and points to its metadata.
2. The agent opens `https://<their Keynest>/connect` with `response_type=code`, its ID, return address, PKCE hash and method, scope, resource and a `state` value of its own. **This page is part of Manager Web.** Nothing is stored about a request that nobody has approved, so strangers can't fill the database.
3. If the feature is on, the owner signs in if needed. The page asks the API to check the request, then shows what §4 describes.
4. The owner gives fresh proof and chooses how long: **1, 7 or 30 days**, with 7 chosen.
5. The API checks everything again, creates the connection and a one-time code that lasts 60 seconds, and gives the page the complete return address: code, `state` and issuer. The page sends the browser there.
6. The agent sends the code and its PKCE secret to `POST /api/v1/agents/token` and receives the token.

**The rules, all enforced on the server:**

- **The request:** a repeated parameter is refused, an unknown one is ignored, and a missing scope means the one scope there is.
- **PKCE with SHA-256 (`S256`), always.** A request without it, or with `plain`, is refused.
- **The return address must match** one listed for that agent exactly. For `localhost`, `127.0.0.1` and `[::1]` only the port may differ, as [RFC 9700](https://www.rfc-editor.org/rfc/rfc9700.html) allows and Claude Code needs. Otherwise it must be `https`. Until the agent and the address are both known to be right, errors stay on the page and never redirect. After that, `invalid_request`, `invalid_scope`, `invalid_target`, `unsupported_response_type` and `access_denied` go back to the agent, with `state` and the issuer. A `state` of more than 1,024 characters is itself an `invalid_request`, and is left out of the answer. **The API builds every such address,** for refusals too, so the page never makes one from its own URL.
- **The resource must be exactly this Keynest's MCP address,** at approval and at the exchange. It is stored with the connection. When the API starts with another address, it ends connections made for the old one.
- **At the exchange,** the agent's ID, the PKCE secret and, if sent, the return address must be right. A wrong one is refused and doesn't spend the code, so someone who only sees the code can't use it up.
- **The code works once.** The exchange claims it in one database update, so two API instances can't both accept it. Its digest is kept while the connection lives. A second exchange with the right secret ends the connection, because the code and the secret were both copied. The cost: an agent that lost the answer and tries again has to be approved again.
- **One scope,** `keynest:public-rules`. Asking for any other is refused.
- **No secret for the agent itself.** Agents on a computer can't keep one, so none is issued or accepted.
- **The exchange and revoke routes** take small form-encoded bodies and refuse browser pages, as the bearer sign-in routes do (ADR-0033 §1).

**The two metadata documents,** complete, built only from `KEYNEST_BROWSER_ORIGIN`:

- **The MCP address's own:** `resource`, `authorization_servers` (this Keynest), `scopes_supported` (the one scope) and `bearer_methods_supported: ["header"]`.
- **The approval's:** `issuer`, `authorization_endpoint` (`/connect`), `token_endpoint`, `revocation_endpoint`, `response_types_supported: ["code"]`, `grant_types_supported: ["authorization_code"]`, `code_challenge_methods_supported: ["S256"]`, `token_endpoint_auth_methods_supported: ["none"]`, `revocation_endpoint_auth_methods_supported: ["none"]`, `scopes_supported`, `authorization_response_iss_parameter_supported: true` and `client_id_metadata_document_supported: true`. Claude [identifies itself by its document](https://claude.com/docs/connectors/building/authentication) only when it sees the last one together with `"none"`.

**The token** is 32 random bytes with the prefix `kna_`. The database holds only its SHA-256 digest, as for sessions. It isn't a signed token, so there is no signing key to protect, and every call reads the connection fresh: disconnecting works on the next request. An agent that signs out can hand its token back at `/agents/revoke`, which ends the connection.

**There is no refresh token.** The token lasts as long as the connection. The MCP specification says short-lived tokens *should* be used. The usual reason is that a stolen token can't be recalled, and here it can be, at once. It also reads nothing private. The alternative, an hourly token plus a rotating refresh token, adds a second long-lived credential in the same file on the same computer. Step 5 decides this again for tokens that can use a login, and must not inherit it.

**Signing in on the way.** Manager Web returns only to the Vault, the Overview and one Account address after sign-in, which protects against being sent elsewhere. The design made `/connect` one more such destination. **As built, it isn't needed:** the sign-in form is part of the approval page, so the owner never leaves it and the list of destinations stays as it was. The page names no agent before the sign-in, and it reads its own query once, when it opens.

### 4. What the owner sees

**The approval page:**

> **Connect Claude Code to Keynest?**
> An app on this computer says it is Claude Code. Keynest can't prove that. Continue only if you just started this, and only if the address in your browser is your Keynest.
> **It can** read Keynest's built-in password rules, look up websites' published rules, and see what this Keynest offers agents.
> **It can't** see your Vault: no passwords, names, addresses, usernames or counts.
> What it reads goes to the company that runs its AI model.
> Sends you back to: `localhost`

- The name comes from Keynest's own list, or is the one the owner typed, never one the agent sends. The return address's host is always shown.
- For an address on this computer, the page adds the warning above, because any program can claim to be Claude Code. For a website it says "claude.ai will be connected".
- **Fresh proof** is the password, plus a code or passkey when two-step sign-in is on. Recovery codes aren't taken. With **Passkey required** on, neither are authenticator codes. A passkey challenge gets a purpose of its own, so one made to unlock or to save an AI key can't approve an agent.
- **Five wrong answers in a row** close approving for that owner, in every session and on every API instance. Once closed, no answer is checked until the owner signs in again, with the second step when two-step is on. Before that, a right answer sets the count back to zero. A password change doesn't. Each answer is counted before it is checked, as for saved AI keys (ADR-0041 §5), in a place that also works without two-step sign-in. It is a count of its own, because the one that the account steps, saved AI keys and run tokens share lives on the second factor.
- The proof is more than public data needs. It makes a stolen session unable to connect an agent, and it is the ceremony step 5 will rely on.
- **Cancel** returns `access_denied`, with `state` and the issuer, to the agent.
- The page can't be shown inside another site, as for all of Manager Web (`frame-ancestors 'none'`).

**Account → Connected agents** lists each connection: the name, when it was approved, when it ends and the day it was last used, with **Disconnect**. Disconnecting needs no password, because it only takes access away. Past connections are listed too, the newest 50.

**A connection also ends** at its end date, on a password change, on "sign out everywhere", when a hand-added agent is removed or a known one leaves the list, when the agent signs out, when its code is used twice, and when Keynest moves to another address. The script for a restored database, `invalidate-restored-authority.sql`, deletes all of them. Turning the feature off refuses every call and ends all connections at the next start, as turning browser sessions off does today.

**Several at once.** An owner may connect the same agent on two computers, so a new approval doesn't replace an old one; the page says how many that agent already has. The API allows at most 10, checked under the owner's lock and counting approvals still waiting for their exchange; the page then asks the owner to disconnect one. An approval whose code isn't exchanged within its 60 seconds ends as "never used".

### 5. Which agents

The owner chooses the agent, as they choose the AI provider ([ADR-0042](ADR-0042-any-ai-provider.md) §1).

- **Known agents,** each an entry in code: name, client ID and return addresses, copied from the document the agent's maker publishes. The first is Claude Code, from [its document](https://claude.ai/oauth/claude-code-client-metadata) as read on December 31, 2026. Others are added in small PRs once their document has been read.
- **Any other agent,** added by the owner on the Account page with a name and a return address, which must be `https` or on this computer. Agents that return through an app address of their own (`name://…`) can't be added. Keynest gives back a client ID to paste into the agent. Claude Code, VS Code and claude.ai's custom connectors all accept one ([Claude](https://claude.com/docs/connectors/building/authentication), [VS Code](https://zuplo.com/learn/mcp/compatibility/clients/vs-code.md)). It works for that owner only. At most 10 per owner.

**Keynest never downloads an agent's document. This departs from the specification,** which says that a server offering this kind of ID should fetch the document and must check what it fetched. Fetching would let anyone make Keynest's server call an address they choose, which ADR-0019 and IDEA-R05 rule out. Instead a person reads the document during review and copies it into code. The costs:

- An agent that isn't on the list, but prefers this kind of ID, arrives at the page and is told how to be added by hand. claude.ai in a browser is one until its document has been read.
- When a maker changes its return address, that agent stops connecting until the list is updated. Adding it by hand still works.

Dynamic registration isn't offered. It is deprecated, and it lets anyone fill the database.

### 6. Our own small approval code, not an authorization server

ADR-0020 says to select "a maintained authorization server". Having looked at how the approval would work here, the maintainer suggested changing that, and the owner agreed (D44).

| | Keynest's own, only what §3 lists (**chosen**) | Spring Security's authorization server | A separate server such as Keycloak |
| --- | --- | --- | --- |
| What runs | One page, two public routes, six owner routes and two metadata documents (§2) | A general OAuth server inside Keynest, with most of it switched off | A second product to install, secure and update |
| Fits Keynest's approval | Yes. Same sign-in, same fresh proof, same page style | With work. Its approval step expects Spring's own sign-in | No. It has its own accounts and approval page |
| Fits the route catalog | Yes | Needs a second gate. It answers in filters, before the catalog's handler check | Outside it |
| Tokens stored as digests | Yes | Only with our own storage code | Its own way |
| Checks we'd still write | All of §3 | Resource, `localhost` ports, the agent list | The token check and the agent list |
| New packages | None | Several, including a JWT library that isn't needed | None in Keynest |
| **Main risk** | **A mistake in our own code** | A mistake in fitting it, and a wider surface | More to run than Keynest itself |

General advice is not to write one's own OAuth server, and that is right for a general one. Most known holes are in the parts left out here: open registration, loose return addresses, optional PKCE, `plain`, refresh tokens, signed tokens, client secrets, several scopes. What remains is real security code all the same: exact comparisons, one hash check, a code that works once even with two requests racing, and the right refusal each time. Each has its own test. An owner route would be needed for listing, disconnecting and adding agents with any of the three. The Spring column wasn't tried; it rests on its [documentation](https://docs.spring.io/spring-security/reference/7.0/servlet/oauth2/authorization-server/protocol-endpoints.html), not on a trial.

**What limits the damage if we get it wrong:** in this step the prize is public data. The code is reviewed by the review agent, tested by the conformance suite and the official client, and must pass the independent security review **before step 5 lets it guard anything private.** If that review prefers a maintained server, only this section changes: the tools, the page and the list stay.

### 7. Storage and records

- **`agent_connections`** is the record of who was allowed what: ID, owner, the agent's list ID or its hand-added ID, name, scope, resource, return address, approved, exchanged, end, how it ended and last-used day, plus the code's digest with its PKCE hash and the token's digest. When a connection ends, its digests are erased at once and the row is kept for 90 days, or for the operator's event retention time if that is set differently, so that an event can still be matched to the agent. The owner sees ended ones, unused ones included, under **Past connections**.
- **`agent_clients`:** the agents an owner added by hand, at most 10. Both tables go with the owner's account row.
- **Not in `.keynest` exports.**
- **Events:** `AGENT_APPROVE`, `AGENT_CONNECT` (the exchange), `AGENT_END` (by the owner, the agent or Keynest itself) and `AGENT_CALL`, with the owner, the outcome, the connection's ID and, for a call, which of the three tools. `security_events` gets two columns for the last two. Never the domain, the input, the answer, a token or a code.
  - The first three show under Recent activity. A code used twice shows as a refused `AGENT_CONNECT`.
  - **Calls:** for each connection, only the first call of each tool in each hour is recorded, so a busy agent can't fill the table. Calls refused before the connection is known go to the log only. Calls don't show under Recent activity, so they can't push a reveal off it.
  - A refused exchange or an unknown token names no owner, with one exception: a second exchange with the right secret names the owner, because the approval says whose it is. So do a right exchange, a token handed back, and an ending by Keynest itself.
  - Deleting an account clears the connection's ID with the account's.
- **Events can be dropped under load,** as all are today (ADR-0027 §7), because they never hold up a request. That is acceptable here, since the row above is written with the approval itself and calls read only public data. Step 5 can't rely on it: ADR-0020 requires a record that is certain before anything private is used.

### 8. Turning it on

`KEYNEST_AGENT_TOOLS_ENABLED`, `false` by default. It needs browser sessions and `KEYNEST_BROWSER_ORIGIN`; without them Keynest doesn't start and says why. With it off, the new routes answer `404` and Account shows nothing new. `/connect` is part of Manager Web, so it still opens; it asks the API first, before sending anyone to sign in, and the `404` tells it to say that this Keynest doesn't offer agent connections. Rows of past connections stay until their 90 days end.

**The proxy must pass one more address to the API,** `/.well-known/oauth-authorization-server`, because agents look for it at the root of the site. Today every documented setup passes only `/api/v1`, and Manager Web answers anything else with its own page, which an agent can't read. The other metadata document lives under `/api/v1`, where the `401` points to it. The guide, `vercel_proxy_config.py` and the ingress checker change with the build. On the owner's test site it is one more routing rule.

**Where it works.** An agent on the owner's computer reaches any Keynest that computer can open over HTTPS. A hosted agent, such as claude.ai in a browser, reaches only a Keynest on the public internet. A plain `http://localhost` setup can't use it, as it can't use browser sessions.

### 9. What this amends

| Rule today | Amendment |
| --- | --- |
| ADR-0020: select a maintained authorization server before implementation | §6: Keynest's own, limited to §3, with an independent review before step 5 uses it |
| ADR-0020: no user URLs in the first tools | Still none from a user. An agent may ask about a domain it names, answered from the pinned list only (§1) |
| ADR-0020: choose client profile, resource address, scopes, lifetimes, approval page and proof, records and their retention, first tools and refusals before implementation | Chosen: §5, §3, §3, §3, §4, §7, §1 and §2 |
| ADR-0027 §2 and §7: one rate limit number per route and network address; fixed event fields | A number per purpose and other keys (§2); two more event columns, and an owner on the events of the two public agent routes and of endings by Keynest itself (§7) |
| The MCP specification: fetch and check an agent's document; short-lived tokens | A list reviewed by a person (§5); a token that lasts 1 to 30 days and can be ended at once (§3) |
| ADR-0038 step 4: the MCP specification of 2025-11-25 | 2026-07-28, answering 2025-11-25 as well |
| ADR-0038 step 4: "built-in policy rules and capability status only" | Adds the pinned website rules |

Unchanged: no Vault values, names, addresses, usernames or counts to an agent; no write tool; an AI provider key is never an agent's identity, and a saved key is never used by one (ADR-0041).

### 10. What step 5 can build on

Step 5, a login for one task with the owner's approval, needs its own ADR. This one leaves it: the connection as the agent's identity, the approval page, the record and Disconnect. It must decide for itself: one approval per task and not per connection, two-step sign-in as a requirement, short tokens, and how a secret reaches a program without reaching the model, which ADR-0043's `keynest run` is about.

## Build order

| Step | What | What changes for security |
| --- | --- | --- |
| 1 | **API:** the agent kind of access, the routes in §2 with their tools, limits and refusals, storage, events, the switch, the proxy tools and the public tests | The first credential that isn't a person's session, and a new public exchange route. One migration. Off by default |
| 2 | **Manager Web:** the approval page, Connected agents and adding an agent by hand | A new page that sends the browser to another address, and a second place where the sign-in form shows |
| 3 | **Guides:** connecting an agent, the operator page with proxy examples, the API reference, the threat model | None |

It comes after `keynest run` in the plan's order, and nothing in it depends on that work. Turning the switch off undoes it. A release without it ignores the two tables, and so wouldn't end connections on a password change. Before going back to one, the operator starts once with the switch off, which ends every connection. If that was skipped, the operator starts the newer release once with the switch off before turning it on again; the older one has no agent routes, so nothing can use a token meanwhile. The rollback guide says so.

**Checked by hand after step 2, before the guide says it works:** the owner turns the switch on at the test site, connects Claude Code and disconnects it. The test site follows `main`, so it can't be earlier. The site has to be opened first: it sleeps, takes minutes to wake, and Claude waits 10 seconds. Nobody can test other agents yet, and the guide says which were tried.

## Tests

The security tests live together under one name, run in CI and are described in a public page, so that anyone can run them. The market research found no product that publishes such tests.

- **Nothing private gets out.** A seeded account holds marked values in every field: passwords, names, addresses, usernames, notes, its own rules, a saved AI key. Every tool, error, header, log line and event, in normal and TRACE logging, is searched for each value, plain, Base64, hex, URL-encoded and reversed. Two owners get byte-identical answers.
- **Tokens stay in their lane.** Each kind of credential against each route in the catalog: an agent token opens the MCP route and otherwise nothing that an anonymous caller couldn't, and nothing else opens that route. Missing, wrong, expired, disconnected, two at once, in the address, with a cookie.
- **Approval.** No or `plain` PKCE; wrong secret; code reused, late, or used by another agent; an exchange by another agent ID or with another return address; two exchanges at once on two instances; return address with another host, path, scheme, user name, extra dot or encoded slash; wrong resource or scope; the issuer on success and refusal; the page inside a frame; the return to `/connect` after sign-in, and to nowhere else; repeated parameters; a stolen session without fresh proof; the fifth wrong answer across sessions and instances, with and without two-step sign-in; a passkey challenge made for another step; an 11th approval while others wait; approving twice at once; an approval page opened by an attacker's link.
- **Endings.** Each way in §4, a changed Keynest address, a token handed back, and going back a release and forward again, including between approval and exchange, and on two API instances.
- **Input.** Oversized, deeply nested, duplicate keys, unknown fields, headers that disagree with the body, domains with Unicode, spaces, IP addresses and 254 characters, and a password sent as a domain, which appears nowhere.
- **Hostile words.** Agent names and list entries with markup or instructions are shown as text.
- **Refusals:** every row of §2's table, and `405` for `GET` and `DELETE` with and without a token.
- **Limits:** each row of §2's table, and one owner's agents not using up another owner's limit.
- **Off means off:** no new route answers, `/connect` asks for nothing, no Account section, no live connection.
- **Interoperability:** an older agent's whole first conversation, with a version Keynest doesn't know; the conformance suite's server scenarios for both versions, and the official Java client, connecting for real. **[needs verification]** which of the suite's scenarios apply to a server with only tools.
- **Core unaffected:** the existing suites pass with the switch on and off.

### What step 1 covers, and what waits

Built and tested with step 1, on H2 and PostgreSQL: equal answers for two owners with every item field marked; every signed-in route against an agent's token; the approval, exchange, ending and refusal cases above that need no page, but for those listed below; two approvals at once, and one code sent to two API instances at once. On H2 only: each limit, and the search of logs and events at TRACE.

Not in step 1:

- **The conformance suite and the official Java client.** They are packages that Keynest doesn't use yet, so adding them needs the owner's yes. Until then, only Keynest's own tests say that it speaks both versions correctly.
- **Going back a release and forward again** with a live connection. Tested are the parts: a start with the switch off ends every connection, and the release before this migration starts on the migrated database.
- **The five wrong answers across two API instances.** The count is one database update, and it is tested across sessions and with eight answers at once on one instance.
- **The existing suites with the switch on.** They run with it off, the default; the agent, run token and two-instance tests turn it on.
- **The public page that describes these tests** came with the guides, step 3: [how the agent tools are tested](../../security/controls/agent-tools-tests.md).

### What step 2 covers

The browser journey in CI runs a whole connection in Chrome and Firefox, with the switch on: a signed-out owner opens the page an agent made, signs in there with two-step sign-in, gives a wrong password once, approves for one day, and lands at the agent's address on the same computer. The script plays the agent: it exchanges the code and asks all three questions while the account holds Vault passwords, a saved AI key, an authenticator key and recovery codes, and no answer may hold any of them. Then Cancel, a link that wants to return to another address, the page inside another site's frame, and Disconnect.

The page's own tests cover the rest: nothing is asked while the feature is off; agent names with markup show as text; an address no agent can have is never opened, even if the API named it; a passkey is asked for this step only; and a late answer after a sign-out is dropped.

Not in step 2: Safari's run has the switch off, so the page isn't tried there; a passkey approval runs only in the page's tests and the API's, not in a real browser; and no real agent has connected yet, which is the check by hand below the build order.

## What risk is left

- **A program can pretend to be Claude Code** on the owner's computer. Keynest says it can't tell. It would get public rules.
- **A copy of the approval page.** This step teaches owners to give their password on a page that a program opened. A false agent could open a look-alike and collect the password and an authenticator code, which would open the whole account. Having a passkey doesn't help, because the copy just asks for a code. Only the **Passkey required** switch stops it, and even then a recovery code typed into the copy works once (ADR-0034). The page and the guide say to look at the address. The risk exists for any sign-in page, and this feature makes such a page more normal.
- **An attacker can send an approval link.** With a hosted agent, an owner who approves it could connect the *attacker's* agent account. Here that gives the attacker public data. The page names the website it connects to. Step 5 must close this before a login is at stake.
- **Whoever copies the agent's file** can ask the same three questions until the end date or Disconnect.
- **The agent's company** learns that this person uses Keynest, and where.
- **Our own approval code** may have a flaw that tests and review missed (§6).
- **A busy or hostile agent** costs a few small database reads and writes per call, up to the limits.

**Threat model, when built:** T16 stops saying that the agent runtime is deferred. A new row covers agent connections: a false agent, a stolen token, a tricked approval and secrets in answers. The owner rates it with step 1. T25 gains the look-alike page.

## Alternatives refused

- **A token the owner pastes into the agent.** Simplest, and most agents on a computer accept it. It has no approval, no agent name to show or record, and teaches people to paste credentials into AI tools. Hosted agents mostly can't use it.
- **No sign-in at all,** since the data is public. ADR-0020 requires it, and the connection is the point of this step.
- **A small program on the owner's computer** that speaks to the agent directly. It would need a credential of its own on that computer, and an install.
- **Tools that check or generate a password.** The password would be in the model's context.
- **A summary of the Vault's health** (IDEA-016). It would be the most useful tool here. Counts say something about the Vault, and ADR-0038 step 4 excludes them. It needs a new owner decision.

## Choices the owner made (D44), with the maintainer's suggestions

The owner accepted the design as written. The question named 1 and accepting the design. It didn't spell out 2 or the three build steps, which the design includes; see Status.

1. **May Keynest use its own small approval code** (§6), with the independent review required before it ever guards a login? Suggestion: yes.
2. **May agents look up websites' published rules** (§1)? Suggestion: yes. It is what makes the tools useful now, and the answer says nothing about you.
3. **Accept the design, built in the three steps above?** Suggestion: yes. [The ranked list](../../design/ai/next-features.md) puts the breach helper first (D45), because this one is groundwork.

## References

- [ADR-0019](ADR-0019-ai-egress-boundaries.md), [ADR-0020](ADR-0020-agent-trust-boundaries.md), [ADR-0027](ADR-0027-shared-security-state.md), [ADR-0030](ADR-0030-policy-interoperability.md), [ADR-0033](ADR-0033-open-security-risks.md), [ADR-0038](ADR-0038-ai-plan.md), [ADR-0041](ADR-0041-saved-ai-keys.md), [ADR-0042](ADR-0042-any-ai-provider.md).
- MCP 2026-07-28: [authorization](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization), [client registration](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization/client-registration), [security considerations](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization/security-considerations), [HTTP transport](https://modelcontextprotocol.io/specification/2026-07-28/basic/transports/streamable-http).
- [RFC 9700](https://www.rfc-editor.org/rfc/rfc9700.html) (OAuth security), [RFC 8707](https://www.rfc-editor.org/rfc/rfc8707.html) (resource), [RFC 9728](https://www.rfc-editor.org/rfc/rfc9728.html) (resource metadata), [RFC 9207](https://www.rfc-editor.org/rfc/rfc9207.html) (issuer).
- Pages were read on December 31, 2026, some from copies stored up to three months earlier. They are read again when each step is built.
