# ADR 0023 — First-owner bootstrap and development mail transport

## Status

**Proposed** — December 2, 2026 (America/Sao_Paulo). Roadmap Phase 7B C1 / M1 closeout / review P1 / maintainer decision D2 / #399. This ADR authorizes no implementation. It amends [ADR-0021](ADR-0021-verified-email-activation.md) only as described under "Relationship to ADR-0021", and only once accepted by a recorded maintainer decision.

## Context

ADR-0021 makes verified email mandatory for **new** accounts and requires operator-configured TLS SMTP and an HTTPS Web origin. `POST /api/v1/auth/register` returns 410. Without mail configuration, signup is unavailable, so a new self-hoster cannot create anyone. The [local setup guide](../../operators/local-setup.md) seeds synthetic owner rows directly in PostgreSQL and states that this is not an onboarding procedure. The roadmap's M1 exit requires a new self-hosted user to create the first owner and store a first Vault item in about ten minutes without editing the database.

Existing owners already have a supported state without verified email: `legacy_access_granted = TRUE` with `email_verified_at` NULL (V8 `ck_users_activation_eligible`). Such owners sign in with their password and see a verification prompt.

## Decision

### 1. One-time setup token

- While **no row exists in `users`**, each API start generates a 256-bit random setup token, keeps only its SHA-256 digest in process memory and writes the token once to the application log at WARN with a fixed, documented prefix and the setup URL path. It is never stored in the database, never returned by any endpoint and never logged again.
- The token expires 60 minutes after startup, after 5 failed presentations, or on restart (a new one is generated if still no owner exists). Comparison is constant-time on the digests.
- Operators can turn the feature off with `keynest.bootstrap.enabled=false` (`KEYNEST_BOOTSTRAP_ENABLED`, default `true`). When off, no token is generated.

### 2. Bootstrap endpoint

- `GET /api/v1/auth/bootstrap` (public) returns only `{"open": true|false}`. It is open only while no owner exists and a token is live. Before setup this reveals that the installation is empty, which the setup page needs and which is not sensitive on an installation with no data.
- `POST /api/v1/auth/bootstrap` (public) takes `token`, `email` and `password`. The password must satisfy the account password policy, and hashing uses the existing password-work admission. The request is rate-limited like other public credential routes.
- The owner is created in a SERIALIZABLE transaction that first confirms `users` is empty. A concurrent second attempt fails, the token is consumed only on success, and every later request gets the same closed response (410, code `BOOTSTRAP_CLOSED`) whether or not the token was ever valid.
- The new owner has `legacy_access_granted = TRUE` and `email_verified_at` NULL, so it behaves exactly like an existing unverified owner: password sign-in works and the verification prompt appears once mail is configured. A security event records the bootstrap without the email address or token.
- Both routes are registered in `RouteAccessCatalog` with route-inventory tests. Once any owner exists, the routes stay registered but closed; bootstrap can never reopen while a user row exists.

### 3. Web setup page

The Web app shows a setup form at `/setup` when the status endpoint reports `open`, asking for the token from the log, an email and a password. After success it signs in through the normal login path. When closed, `/setup` redirects to sign-in.

### 4. Development-only log mail transport (separate slice)

`keynest.verification-mail.transport=log` writes verification messages, including their links, to the application log instead of sending them. It is accepted only when the Spring profile `dev` is active and the configured Web origin is `http://localhost` or `http://127.0.0.1` (any port). Any other combination fails startup. It is never selected automatically: an unset or invalid SMTP configuration still disables signup as ADR-0021 requires.

## Relationship to ADR-0021

- ADR-0021's rule that **new** accounts need verified email stays unchanged for every account except the first. The first owner proves control of the server (the log) instead of a mailbox, which is stronger authority for an installation's operator, and is then treated as an existing unverified owner.
- ADR-0021's "no silent console-mail fallback" stays true: the log transport is an explicit development setting that refuses to start outside a local development profile.
- AGENTS.md forbids raw tokens in logs. The setup token is the one deliberate exception: it grants only the creation of the first owner, expires within an hour or after five failures, and stops existing once any owner exists. Operators who forward logs to shared systems can set `KEYNEST_BOOTSTRAP_ENABLED=false` and create the first owner through a later supported path.

## Alternatives considered

- **Unverified signup switch:** rejected by ADR-0021 and still rejected; it would open signup to anyone who reaches the server.
- **Token in a file instead of the log:** more private, but harder in container setups where the log is the operator's normal channel. Possible later option; not the default.
- **CLI command against the database:** needs shell access to the API container and duplicates password hashing and policy outside the API. Rejected for the first slice.
- **First visitor becomes owner (no token):** anyone who reaches a fresh installation first would own it. Rejected.

## Threats and residual risk

- **Log exposure (new threat-model entry when implemented):** anyone who reads the log during the first hour of an empty installation can create the owner. Mitigated by expiry, failure limit, single use and the off switch.
- **Race on an exposed fresh install:** an attacker who sees the token first wins; the legitimate operator sees `BOOTSTRAP_CLOSED` and an owner they did not create. Documented recovery: stop, reset the database of the fresh install, restart.
- **Enumeration:** the status endpoint reveals only whether the installation is empty.

## Required evidence before acceptance of an implementation

- Tests: closed after first owner (including restart), wrong/expired/replayed token, failure limit, two concurrent bootstrap requests (exactly one owner), password policy enforced, disabled flag generates no token, token never in responses or later logs, route inventory, log transport refusing every non-local or non-dev combination.
- Docs: README quickstart, `docs/operators/local-setup.md`, `docs/operators/verification-mail.md`, a new security control page, threat model entry, CHANGELOG.
- The M1 exit walkthrough from a clean checkout, timed, without editing the database.

## Rollback

Removing the feature leaves any bootstrapped owner as a normal existing unverified owner; no schema or data change is involved.

## References

- [ADR-0021 verified-email activation](ADR-0021-verified-email-activation.md)
- [Source, product and market review, finding P1](../../design/2026-12-02-source-product-market-review.md)
- [Roadmap §7 decision D2](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions)
