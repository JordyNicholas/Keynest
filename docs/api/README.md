# Manager HTTP API and formats

Paths below use the `/api/v1` base. Start the API using [local setup](../operators/local-setup.md) or [deployment](../operators/deployment.md). Account and Vault requests use `Authorization: Bearer <token>`. The server checks session validity and item ownership. See the [handler access inventory](../security/controls/api-authentication.md) for public, optional, and protected routes.

## Account and sessions

| Method | Path | Purpose |
| --- | --- | --- |
| POST | `/auth/register` | Retired since 0.2.0: fixed HTTP 410 `REGISTRATION_REQUIRES_VERIFICATION`, no account or session |
| GET, POST | `/auth/bootstrap` | [First-owner setup](../security/controls/first-owner-bootstrap.md) of an empty installation with the one-time token from the API log; `{"open":…}` status, then 201/403/400/410 codes (a body above 400 KiB is `413 REQUEST_TOO_LARGE`); no session |
| POST | `/auth/registrations/request`, `/auth/registrations/activate` | Email-only intent and explicit [verified activation](account-verification.md); no session on activation |
| POST | `/account/email-verification/request`, `/account/email-verification/confirm` | Fresh-password request and same-session owner confirmation |
| POST | `/auth/login` | Verify the account password and issue a session. With browser sessions on, a request from a browser page (`Origin` or `Sec-Fetch-Site` present) gets `403 bearer_from_browser` here, on the code step and on every bearer use ([ADR-0033](../architecture/decisions/ADR-0033-open-security-risks.md) §1); scripts and other non-browser clients are not affected. The body is a JSON object with only `email` and `password` strings, at most 400 KiB (`413 REQUEST_TOO_LARGE`); anything else is `400 LOGIN_INVALID_REQUEST`. Absent, null or wrong credentials keep the generic `401` |
| POST | `/auth/login/second-factor` | The code step of a sign-in with [two-step sign-in](../operators/second-factor.md) on: `/auth/login` then answers a correct password with `{"secondFactorRequired":true,"challenge":…,"expiresAt":…}` and no session, and this route takes `{"challenge","code"}` or `{"challenge","recoveryCode"}` and issues the session. A refused challenge or code is the same generic `401` whatever the reason; a malformed body is `400` and an oversized one `413` ([ADR-0029](../architecture/decisions/ADR-0029-manager-second-factor.md) §3) |
| POST | `/auth/me` | Check session/identity; owners also get `emailVerified` |
| POST | `/auth/logout` | End the current session |
| POST | `/auth/logout-all` | Verify the current password and revoke all account sessions |
| POST | `/auth/password` | Change the account password and replace its sessions |
| POST, GET | `/browser/bootstrap`, `/browser/login`, `/browser/login/second-factor`, `/browser/session`, `/browser/logout`, `/browser/unlock` | Opt-in same-origin [browser cookie sessions](../operators/browser-sessions.md); off by default and absent unless enabled (#413) |
| GET | `/account/activity` | The signed-in owner's own security events of the last seven days, newest first, at most 50: `{"events":[{"occurredAt","action","outcome"}],"windowDays":7,"reveals":n}`, no-store. Only owner-facing actions (Vault changes, reveals, backups, sign-out, password and second-factor changes; not routine reads, and not sign-ins, which record no account), and only time, action and outcome; no address, item or secret. `reveals` counts the successful reveals of the seven days ([ADR-0033](../architecture/decisions/ADR-0033-open-security-risks.md) §2). Events reach the table after a short buffer |
| GET, PUT | `/account/password-policy` | Read or update [account password rules](account-password-policy.md) |
| POST | `/account/password-policy/preview` | [Impact preview](policy-help.md#impact-preview): counts of the items a draft of the account rules would fail, without saving; one reveal for a browser session |
| GET, POST | `/account/second-factor`, `/account/second-factor/setup`, `/account/second-factor/confirm`, `/account/second-factor/recovery-codes`, `/account/second-factor/disable` | Status of two-step sign-in, then turning it on (password, then a code from the new key), new recovery codes (password and a code) and turning it off (password and a code or recovery code), as [ADR-0029](../architecture/decisions/ADR-0029-manager-second-factor.md) §2 describes. Every answer is no-store, and the key and recovery codes are returned only once |

See the [session transport decision](../architecture/decisions/ADR-0007-session-token-storage-and-browser-transport.md) and the separate contracts for [owner-wide sign-out](../architecture/decisions/ADR-0017-owner-wide-session-revocation.md) and [password change](../architecture/decisions/ADR-0018-account-password-change.md).

New signup requires a complete valid installation SMTP configuration; missing/invalid mail keeps it unavailable. Existing owners retain access. See the [activation transition guide](../operators/account-activation.md); this signup change came with 0.2.0.

## Vault

| Method | Path | Purpose |
| --- | --- | --- |
| GET, POST | `/vault/items` | List items or create one. Create accepts `generate: true` and a [`kind`](vault-credential-kinds.md) |
| GET, PUT, DELETE | `/vault/items/{id}` | Read metadata, update, or delete one item. Delete moves it to [Recently deleted](vault-recently-deleted.md) |
| POST | `/vault/items/batch-delete` | [Move up to 500 selected items to Recently deleted](vault-batch-delete.md) after an account password check, all or nothing |
| GET | `/vault/recently-deleted` | [List items in Recently deleted](vault-recently-deleted.md#list) with the date each is deleted for good |
| POST | `/vault/recently-deleted/{id}/recover` | [Recover one item](vault-recently-deleted.md#recover), no password |
| POST | `/vault/recently-deleted/delete-permanently` | [Delete up to 500 items in Recently deleted for good](vault-recently-deleted.md#delete-for-good) after an account password check, all or nothing |
| POST | `/vault/site-rules` | [Site rules and change-password link](vault-site-rules.md) for an item URL, from the pinned site list; no network call, no-store |
| POST | `/vault/item-rules/correct` | [Add a website's stated rules to an item's own rules](vault-site-rules.md#correct-an-items-own-rules) after it refused a password; no AI, no network call, never stored |
| POST | `/vault/health` | [Vault health report](vault-health.md): passwords that fail the current rules, reused passwords, expiry and age, computed on demand and never stored |
| POST | `/vault/breach-check` | [Saved items at a breached company or site](breach-helper.md#find-the-affected-items), with what to do about each; no AI, never stored |
| POST | `/vault/items/{id}/recovery-codes/use` | [Mark one recovery code used](vault-credential-kinds.md#recovery-codes-mark-one-used) against the revealed generation |
| POST | `/vault/items/{id}/reveal` | Open a sealed password with a `no-store` response. `generation` is the item generation proved by item AAD v2 (ADR-0025 §3), or `null` for a row below item AAD v2. A browser session gets `403 reveal_unlock_required` after 10 reveals in five minutes, until `/browser/unlock` ([ADR-0033](../architecture/decisions/ADR-0033-open-security-risks.md) §2) |
| GET | `/vault/overview` | [Account summary](vault-browsing.md#overview) from owner-scoped metadata |
| POST | `/vault/items/search` | [Bounded metadata search](vault-browsing.md#search-page) |
| POST | `/vault/exports/preview`, `/vault/exports/download` | [Review and download an encrypted backup](vault-export.md) |
| POST | `/vault/restores/preview`, `/vault/restores/apply` | Review conflicts and apply an [authenticated restore](../architecture/decisions/ADR-0015-authenticated-native-restore.md) |

See [expiry inputs](../manager/vault.md#additive-api-contract), [native backup and schema](vault-portability.md), and [restore conflict resolution](../architecture/decisions/ADR-0016-restore-conflict-resolution.md).

## Run tokens

For [`keynest run`](../manager/keynest-run.md) ([decision](../architecture/decisions/ADR-0043-keynest-run.md)). Off unless `KEYNEST_RUN_TOKENS_ENABLED=true`. Every answer is `no-store`, and a refusal is `{"error":"<code>"}`.

| Method | Path | Purpose |
| --- | --- | --- |
| GET | `/account/run-tokens` | The owner's tokens: name, items and variable names, dates and number of uses, never a token. Works whatever the switch says |
| POST | `/account/run-tokens` | Make one, from a browser session, with the account password and, with two-step sign-in on, a code or a passkey. The token is in this answer only |
| POST | `/account/run-tokens/{id}/revoke` | End one at once. Works whatever the switch says |
| POST | `/run/secrets` | Takes a run token as the bearer and an empty body, and answers the secrets it covers, all or none. It takes no session, and no other route takes a run token |

- **Make one:** `{"password": "…", "code": "123456", "name": "Website deploy", "expiresInDays": 30, "variables": [{"name": "DATABASE_PASSWORD", "itemId": "…"}]}`, with `"passkey"` in place of `"code"`, or neither with two-step sign-in off. `expiresInDays` is 1, 7, 30 or 90, and there are 1 to 25 variables, each item once. The passkey answers a check from `POST /browser/passkey-check` with the purpose `run-token`.
- **Read secrets:** `401` means that the token is unknown, expired, revoked or unreadable, without saying which. `409 RUN_SECRET_UNAVAILABLE` lists in `variables` the names that couldn't be filled. `429` carries `Retry-After`. `503 RUN_UNAVAILABLE` means that trying later can help. A request from a web page is refused with `403`, and `404 RUN_TOKENS_DISABLED` means that the switch is off.

## Connected agents

For AI agents that an owner connects. Off unless `KEYNEST_AGENT_TOOLS_ENABLED=true`; while off, every route answers `404`. They read public password rules, never the Vault.

| Method | Path | Purpose |
| --- | --- | --- |
| POST | `/mcp` | [The three tools](agent-tools.md#tools), for an agent's token only |
| GET, POST | `/mcp/metadata`, `/agents/token`, `/agents/revoke`, and `/.well-known/oauth-authorization-server` at the root of the site | [Connecting](agent-tools.md#connecting) and signing out |
| GET, POST | `/account/agent-runs` and below, `/helper/session`, `/helper/tasks`, `/helper/end` | [Agent runs](agent-runs.md): the setup for agent access you approve. Being built; it has its own switch, and releases no login |
| GET, POST | `/account/agents`, `/account/agents/check`, `/account/agents/approve`, `/account/agents/{id}/disconnect`, `/account/agents/added`, `/account/agents/added/{id}/remove` | [The owner's side](agent-tools.md#for-the-owner): list, approve, disconnect, add by hand |

## Password tools

| Method | Path | Purpose |
| --- | --- | --- |
| GET | `/tools/health` | Read the tools status, the default policy ID, and whether the vault uses the public demo key (`demoKey`) and the demo seal and open answer (`developmentTools`); no sign-in |
| GET | `/tools/policy` | Read the effective policy, with optional matching `policyId` |
| POST | `/tools/generate` | Generate under the effective policy |
| POST | `/tools/validate` | Validate a sample for `create`, `update`, `rotate`, or `generate` |
| POST | `/tools/hash-password`, `/tools/verify-password` | Hash or verify an Argon2id value. Like `/tools/validate` and `/tools/generate`, open to anyone, to signed-in owners only (`401` otherwise) or to no one (`404`), per [`KEYNEST_PUBLIC_TOOLS`](../operators/runtime.md#who-may-use-the-password-tools) |
| POST | `/tools/seal`, `/tools/open` | Optional local demo operations |
| GET, POST | `/account/ai-keys`, `/account/ai-keys/confirm`, `/account/ai-keys/{providerId}/remove` | The owner's [saved AI provider keys](saved-ai-keys.md): list, save, confirm the session, remove. Never returns a key |
| POST | `/ai/policy/explain` | [Optional authenticated built-in-policy explanation](policy-explanations.md) |
| POST | `/ai/rules/suggest` | [Optional rules suggested from a site's pasted text](policy-help.md#rules-suggestion), with the owner's key; off unless both AI switches are on |
| POST | `/ai/rules/read-error` | [Read the error a website showed](policy-help.md#read-a-websites-error) when it refused a password, with the owner's AI provider, to fill in the form that corrects an item's rules; off unless both switches are on |
| POST | `/ai/breach/clean`, `/ai/breach/read` | [Take private details out of a pasted breach email](breach-helper.md#clean-a-pasted-email), and read what is left with the owner's AI provider; off unless both switches are on |

HTTP verification accepts Argon2id hashes within 64 MiB, three iterations, and one lane. Unsupported hashes return `valid: false`. Use the [Java library](../libraries/README.md) for hashes requiring different work factors. The standalone local API enables the documented seal/open demo. Docker disables it by default. See the [runtime guide](../operators/runtime.md) and [admission controls](../security/controls/availability.md) for hashing capacity, 429/503 behavior, and deployment limits.

## Duplicate creation

Vault creation returns HTTP 409 with `code: VAULT_ITEM_DUPLICATE` and `Cache-Control: no-store` when the signed-in owner already holds an item of the same kind with the same stored username, password and website URL. The label is not part of the match. Blank and omitted URLs both count as missing. Other owners are not candidates. This guard applies to creation; explicit restore choices remain governed by the restore contract.
