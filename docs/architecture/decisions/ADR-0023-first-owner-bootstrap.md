# ADR 0023 — First-owner bootstrap and development mail transport

## Status

**Accepted** — December 2, 2026 (America/Sao_Paulo), by recorded maintainer decision on the PR that changed this status (#402, refs #399). Proposed the same day in #400 and reviewed in three rounds by the review agent. Roadmap Phase 7B C1 / M1 closeout / review P1 / maintainer decision D2 ([roadmap §7](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions)). Acceptance authorizes implementation only through focused PRs that bring the evidence listed under "Required evidence before an implementation is accepted"; each is major, with classes per slice (M-a/M-b, plus M-c for the claim-table migration and M-d for new endpoints and properties). It amends [ADR-0021](ADR-0021-verified-email-activation.md) only as listed under "Relationship to ADR-0021 and AGENTS.md". It does not itself change AGENTS.md; the implementation PRs carry the AGENTS.md exceptions named below.

## Context

ADR-0021 makes verified email mandatory for **new** accounts and requires operator-configured TLS SMTP and an HTTPS Web origin. `POST /api/v1/auth/register` returns 410. Without a complete mail configuration, signup is unavailable, so a new self-hoster cannot create anyone. The [local setup guide](../../operators/local-setup.md) seeds synthetic owner rows directly in PostgreSQL and says this is not a production onboarding procedure. The roadmap's M1 exit requires a new self-hosted user to create the first owner and store a first Vault item in about ten minutes without editing the database.

Existing owners already have a supported state without verified email: `legacy_access_granted = TRUE` with `email_verified_at` NULL (V8 `ck_users_activation_eligible`). The Web account page shows a verification prompt whenever `emailVerified` is false; whether the verification request then succeeds depends on mail configuration.

## Decision

### 1. Durable, single-winner claim

A new table records that bootstrap happened:

`installation_bootstrap(id SMALLINT PRIMARY KEY CHECK (id = 1), owner_id UUID REFERENCES users(id) ON DELETE SET NULL, completed_at TIMESTAMP WITH TIME ZONE NOT NULL)`

Creating the first owner inserts the owner and this row in one transaction at the normal isolation level. The primary key allows exactly one successful insert on PostgreSQL and H2; a losing concurrent attempt rolls back and gets the closed response, never a 500. Bootstrap is **open** only while this table has no row **and** `users` has no row. Once the row exists, bootstrap never reopens, even if users are later deleted. The row also records which owner was bootstrapped, so that owner can be told apart from owners preserved by the V8 migration. If the bootstrapped owner is later deleted, the row stays with `owner_id` NULL and bootstrap stays closed. The migration that creates the table also inserts the row (with `owner_id` NULL) when `users` already has rows, so installations whose owners predate this feature are closed too. This needs a migration (merge class M-c in the implementation PR).

### 2. One-time setup token per process

- While bootstrap is open, each API process start generates a 256-bit random token, keeps only its SHA-256 digest in memory and writes the token once to the application log at WARN, with a fixed documented prefix and the setup path (`/setup`). The token never appears in a URL, a response or any later log line.
- Each token is valid for 60 minutes after that process started. Each start while bootstrap is open opens a new window with a new token, so a restarting process keeps opening windows until setup completes or the feature is turned off. Run a single API replica during setup: a token is valid only on the process that logged it.
- Wrong tokens are rejected and counted by the per-client rate limit like other public credential routes (the POST is added to `ApiPaths.RATE_LIMITED_POSTS`). A wrong token does **not** invalidate the real one, so an outsider cannot disable setup. The guessing bound is the token's 256-bit entropy.
- `keynest.bootstrap.enabled` (`KEYNEST_BOOTSTRAP_ENABLED`, default `true`) turns the feature off; when off, no token is generated and both routes report closed.
- With the in-memory H2 default profile, every restart empties the database, so bootstrap reopens on each start. Durable closure applies only to persistent databases.

### 3. Bootstrap endpoints

- `GET /api/v1/auth/bootstrap` (public) returns only `{"open": true|false}`. It is `true` only while the feature is enabled, no claim row and no user exist, and this process's token window is still running. The value comes from a cached flag that flips once to closed (on success or when the window ends), so it does not query the database on every call. Before setup this reveals that the installation is empty, which the setup page needs.
- `POST /api/v1/auth/bootstrap` (public) takes `token`, `email` and `password`. The email uses ADR-0021's trimmed, lowercase identity and new-signup address syntax; `delivery_email` stays NULL. The password must satisfy the account password policy, and hashing uses the existing password-work admission. Success creates the owner with `legacy_access_granted = TRUE` and `email_verified_at` NULL, inserts the claim row and records a security event without the email address or token.
- After success, and for any request while closed, the response is 410 with code `BOOTSTRAP_CLOSED`, whether or not the presented token was ever valid.
- Both routes get `ApiPaths` constants and are registered in `RouteAccessCatalog` as public, with route-inventory tests.

### 4. Web setup page

The Web app shows a setup form at `/setup` when the status endpoint reports `open`, asking for the token from the log, an email and a password. After success it signs in through the normal login path. When closed, `/setup` explains that setup is not available and, for a new installation, that restarting the API logs a new token; it links to sign-in.

### 5. Development-only log mail transport (separate slice)

`keynest.verification-mail.transport=log` writes verification messages, including their links and raw tokens, to the application log instead of sending them. The implementation adds a new Spring profile `dev` that no shipped Compose, Railway or configuration file activates. The transport is accepted only when `dev` is active and the Web origin is `http://localhost`, `http://127.0.0.1` or `http://[::1]` (any port). Every start with it enabled logs a WARN banner. Any other combination fails startup. That is a deliberate fail-closed exception to ADR-0021's rule that bad mail configuration must not take sign-in down, because a log transport in the wrong environment would leak activation links. The origin check catches misconfiguration; it does not prove the server is unreachable from other machines. The transport is never selected automatically: an unset or invalid SMTP configuration still disables signup as ADR-0021 requires.

## Relationship to ADR-0021 and AGENTS.md

- **Bootstrap** amends, for exactly one account per installation, ADR-0021's rules that only owners present at the V8 upgrade receive legacy access, that new accounts are inserted verified, and that no admin insert path or flag may bypass verification. The first owner proves control of the server log instead of a mailbox; that is a different authority, not a stronger one. Every later account still follows ADR-0021.
- **The log transport** amends, for the `dev` profile only, ADR-0021's fixed-HTTPS-origin rule and its ban on raw tokens in console output and diagnostics. While it is enabled, anyone with log access can activate any pending signup.
- **AGENTS.md** forbids raw tokens in logs. The bootstrap implementation PR adds a named exception for the setup token; the log-transport PR adds a second, development-only exception. Each is a recorded maintainer decision in its PR.

## Alternatives considered

- **Unverified signup switch:** rejected by ADR-0021 and still rejected; anyone who reaches the server could register.
- **Token in a file instead of the log:** more private, but harder where the log is the operator's normal channel. Possible later option.
- **CLI command against the database:** needs shell access to the API container and duplicates hashing and policy outside the API. Rejected for this slice.
- **First visitor becomes owner:** anyone who reaches a fresh installation first would own it. Rejected.
- **SERIALIZABLE create-if-empty:** H2's SERIALIZABLE level does not guarantee serial equivalence for concurrent writes, and PostgreSQL would surface serialization failures. The claim row is simpler and works on both.

## Threats and residual risk

- **Log exposure:** anyone who reads the log while bootstrap is open can create the owner. Mitigated by the per-process window, single use, durable closure and the off switch. Operators who forward logs to shared systems should set `KEYNEST_BOOTSTRAP_ENABLED=false` until a non-log option exists. Becomes a new threat-model entry with the implementation.
- **Race on an exposed fresh install:** whoever presents a valid token first wins; the operator then sees `BOOTSTRAP_CLOSED` and an owner they did not create. Recovery: stop, reset the fresh database, restart.
- **Enumeration:** the status endpoint reveals only whether the installation is empty.

## Required evidence before an implementation is accepted

- Tests: closed after first owner and after restart on PostgreSQL; closed after users are deleted, including the bootstrapped owner (`owner_id` becomes NULL); the migration closes installations that already have users; the status turns closed when the token window ends; two concurrent bootstrap requests yield exactly one owner on both PostgreSQL and H2; wrong tokens do not invalidate the real one and are rate-limited; expired token; password policy enforced; disabled flag generates no token; the token appears in no response, URL or later log line; route inventory; the log transport refuses every non-`dev` or non-local combination and logs its banner.
- Docs: README quickstart, `docs/operators/local-setup.md`, `docs/operators/verification-mail.md`, a new security control page, threat model entry, AGENTS.md exceptions, CHANGELOG.
- The M1 exit walkthrough from a clean checkout, timed, without editing the database.

## Rollback

Removing the feature leaves any bootstrapped owner as an existing unverified owner. The `installation_bootstrap` table can stay (it is only read by this feature) or be dropped by a later migration.

## References

- [ADR-0021 verified-email activation](ADR-0021-verified-email-activation.md)
- [Source, product and market review, finding P1](../../design/2026-12-02-source-product-market-review.md)
- [Roadmap §7 maintainer decisions](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions)
- [H2 transaction isolation](https://h2database.github.io/html/advanced.html)
