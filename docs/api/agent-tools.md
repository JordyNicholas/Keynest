# Agent tools

The Manager API implements [ADR-0044](../architecture/decisions/ADR-0044-read-only-agent-tools.md): an AI agent that an owner approved can ask three questions over the [Model Context Protocol](https://modelcontextprotocol.io) (MCP). It is off by default; see the [operator page](../operators/agent-tools.md). The [account guide](../manager/account.md#connected-agents) covers the pages.

While the switch is off, every route on this page answers `404`. Account refusals are `{"error":"<code>"}`, and every answer is `no-store`, except the per-client limit's own `429` and `503`.

## For an agent

| Method | Path | Who can use it |
| --- | --- | --- |
| POST | `/api/v1/mcp` | An agent's token, as `Authorization: Bearer kna_…` |
| GET | `/api/v1/mcp/metadata` | Anyone. The `401` of the route above points to it |
| GET | `/.well-known/oauth-authorization-server` | Anyone. The only address outside `/api/v1` |
| POST | `/api/v1/agents/token` | Anyone with a one-time code and its secret |
| POST | `/api/v1/agents/revoke` | Anyone with an agent's token, which it ends |

An agent's token works on no other route, and no other credential works on `/api/v1/mcp`. Requests from a web page are refused on the three `POST` routes.

### Tools

| Tool | Input | Answer |
| --- | --- | --- |
| `keynest_builtin_rules` | None | `policies`: for each, its `id`, its `rules` in plain words, `passwordRules` (a Password Rules string, or `null` when the language can't express them) and `notInPasswordRules` |
| `keynest_website_rules` | `domain`, a plain host name such as `example.com` | `listed`, `matchedDomain`, `passwordRules`, `minLength`, `maxLength`, `changePasswordPage` and `listDate` |
| `keynest_status` | None | `tools`, `protocolVersions`, `websiteListDate` and `limits`, which says what this connection can't do |

Every answer comes from the release, so two owners get the same one. `matchedDomain` can be a parent of the domain asked for. Keynest looks the domain up in its own list, and doesn't contact the website, store the domain or log it. An input with an unknown field is refused, as a tool answer marked as an error.

### Protocol

One JSON answer to each request, without streams or server sessions. `GET` and `DELETE` answer `405`. A body can hold 16 KiB.

| MCP version | Recognized by | Methods |
| --- | --- | --- |
| 2026-07-28 | Everything that isn't the one below | `server/discover`, `tools/list`, `tools/call` |
| 2025-11-25 | An `initialize` request, or `MCP-Protocol-Version: 2025-11-25` | `initialize`, `ping`, `tools/list`, `tools/call`, and notifications, which answer `202` |

| HTTP | When |
| --- | --- |
| 401 | No token, or one that is wrong, expired or disconnected, without saying which. `WWW-Authenticate` names the metadata address and the scope |
| 403 | The request came from a web page |
| 400 | A cookie and a token together; or the protocol's own error for a bad header, version or request |
| 404 | With the protocol's error `-32601`, an unknown method of the 2026-07-28 version. Without it, the switch is off |
| 413, 415 | Too large, or not JSON |
| 429 | Over a [limit](../operators/agent-tools.md#limits), with `Retry-After` |
| 503 | The limits can't be checked just now |

Whether these answers satisfy the protocol's official conformance suite is **not yet verified**; only Keynest's own tests have checked them.

### Connecting

OAuth's authorization code with PKCE, kept to what one scope needs:

- **The approval page** is `/connect` on the Web origin, with `response_type=code`, `client_id`, `redirect_uri`, `code_challenge`, `code_challenge_method=S256`, `resource` and, if the agent uses them, `state` and `scope`. The only scope is `keynest:public-rules`. `resource` must be exactly the address of `/api/v1/mcp`.
- **The agent** is one on Keynest's own list, which identifies itself by its maker's client ID document, or one that the owner added by hand. Keynest never downloads that document, and there is no dynamic registration.
- **The return address** must be listed for that agent exactly. For `localhost`, `127.0.0.1` and `[::1]` only the port may differ.
- **The code** lasts 60 seconds and works once. `POST /api/v1/agents/token` takes it form-encoded as `code`, with `grant_type=authorization_code`, `client_id`, `code_verifier`, `resource` and, if sent, `redirect_uri`. Using it a second time with the right secret ends the connection.
- **The token** lasts as long as the connection, 1, 7 or 30 days. There is no refresh token: the owner approves again.
- **Refusals** there are OAuth's own: `invalid_grant`, `invalid_request`, `invalid_client`, `invalid_target` and `unsupported_grant_type`, each with `400`. An agent has no secret of its own, so sending one, or an `Authorization` header, is `invalid_client`. A body over 4 KiB is `413`, a web page gets `403`, and too many requests `429`.
- **Signing out:** `POST /api/v1/agents/revoke` takes the form field `token`. Ending an unknown token answers `200` too.

## For the owner

| Method | Path | Purpose |
| --- | --- | --- |
| GET | `/api/v1/account/agents` | `address` to add in an agent, `connections`, `past` ones and agents `added` by hand, never a token |
| POST | `/api/v1/account/agents/check` | What a request, `{"query": "…"}`, would connect. Stores nothing |
| POST | `/api/v1/account/agents/approve` | Approve it, with fresh proof |
| POST | `/api/v1/account/agents/{id}/disconnect` | End one connection at once |
| POST | `/api/v1/account/agents/added` | Add an agent by hand: `{"name": "…", "returnAddress": "https://…"}` |
| POST | `/api/v1/account/agents/added/{id}/remove` | Remove one, which ends its connections |

Listing and disconnecting work with a bearer session too. The rest need a [browser session](../operators/browser-sessions.md), with its CSRF check.

**Check** and **approve** answer a request they can't accept with `200`: `{"status": "refused", "problem": …}` with `UNREADABLE`, `UNKNOWN_AGENT` or `RETURN_ADDRESS`, to show on the page; or `{"status": "return", "location": …}` once the agent and its address are known to be right. Keynest builds every `location`.

**Approve** takes `{"query": "…", "days": "7", "password": "…", "code": "123456"}`, with `"passkey"` in place of `"code"`, or neither with two-step sign-in off. `days` is `"1"`, `"7"` or `"30"`. The passkey answers a check from `POST /api/v1/browser/passkey-check` with the purpose `agent-approve`. Recovery codes aren't taken. The answer is `{"status": "approved", "location": …}`.

| HTTP | Code | Meaning |
| --- | --- | --- |
| 403 | `AGENT_PASSWORD_INCORRECT`, `AGENT_CODE_INCORRECT`, `AGENT_PASSKEY_INCORRECT` | Wrong answer; each counts toward five |
| 403 | `AGENT_CODE_ALREADY_USED` | A code works once, also after sign-in; wait for the next one. Not counted |
| 403 | `AGENT_SECOND_STEP_NEEDED`, `AGENT_PASSKEY_REQUIRED` | Two-step sign-in, or **Passkey required**, is on |
| 403 | `AGENT_APPROVAL_CLOSED` | Five wrong answers in a row. Approving stays closed for this owner until their next browser sign-in, with the second step when two-step sign-in is on |
| 403 | `AGENT_BROWSER_SESSION_REQUIRED` | A bearer session can't do this |
| 409 | `AGENT_TOO_MANY_CONNECTIONS`, `AGENT_TOO_MANY_ADDED` | 10 already; disconnect or remove one first |
| 429 | `RATE_LIMITED`, `rate_limit_exceeded` | Too many wrong passwords in this browser session ([limits](../security/controls/login-throttling.md#passwords-given-again-in-a-browser-session)); or the per-client limit |
| 400, 413 | `AGENT_INVALID_REQUEST`, `AGENT_NAME`, `AGENT_RETURN_ADDRESS`, `AGENT_REQUEST_TOO_LARGE` | The body, the name or the return address isn't acceptable |
| 404 | `AGENT_NOT_FOUND` | No such connection or added agent of this owner |
| 401 | `AGENT_SESSION_ENDED` | The session or password changed meanwhile |
| 503 | `AGENT_PASSWORD_BUSY`, `AGENT_FAILED` | Try again |

## Events

`AGENT_APPROVE`, `AGENT_CONNECT` and `AGENT_END` show in the owner's Recent activity. `AGENT_CALL` names the tool and never the input ([security events](../security/events.md)).
