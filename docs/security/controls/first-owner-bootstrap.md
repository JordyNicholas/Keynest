# First-owner bootstrap

ADR-0023 / #399, roadmap Phase 7B C1. This page describes how a new, empty installation creates its first owner without mail configuration or database edits. It does not change signup for any later account: [ADR-0021](../../architecture/decisions/ADR-0021-verified-email-activation.md) verified-email activation still applies. The development-only log mail transport is a separate slice.

## Behavior

- **Token.** When the API starts with `KEYNEST_BOOTSTRAP_ENABLED=true` (the default) and the database has no `users` row and no `installation_bootstrap` row, it generates a random 256-bit token, keeps only its SHA-256 digest in memory and writes the token once to the log at WARN, prefixed `KEYNEST SETUP TOKEN:`. The token is never stored, returned by an endpoint or logged again.
- **Window.** The token is valid for 60 minutes after that process started. Each restart while the installation is still empty opens a new window with a new token. A token is valid only on the process that logged it, so run a single API replica during setup.
- **Status.** `GET /api/v1/auth/bootstrap` returns `{"open":true}` only while the feature is enabled, the installation was empty at startup and the window is running. The value is cached in memory and flips to closed once, on success or when the window ends.
- **Creation.** `POST /api/v1/auth/bootstrap` with `token`, `email` and `password`:
  - `201 BOOTSTRAP_OWNER_CREATED`: the owner is created with the new-signup address syntax (trimmed, lowercased identity), a password of at least 15 characters, `legacy_access_granted = TRUE`, no verified email and no delivery address. The account then behaves like an existing owner whose email is not verified yet: password sign-in works and the account page offers verification once mail is configured.
  - `403 BOOTSTRAP_TOKEN_INVALID`: wrong token. A wrong token never invalidates the real one; the route is rate-limited per client like other public credential routes.
  - `400 BOOTSTRAP_INVALID_REQUEST`: invalid email or password, or a body that is not a JSON object of only `token`, `email` and `password` strings; the token stays usable.
  - `413 REQUEST_TOO_LARGE`: the body is above 400 KiB, whether declared by `Content-Length` or sent chunked. At most 400 KiB + 1 byte is read; the body is never fully parsed first (#405).
  - While setup is closed, every request gets `410` first, before the body is read; `400` and `413` apply only while it is open.
  - `410 BOOTSTRAP_CLOSED`: setup is closed (after success, after the window, when disabled, or when any user or claim row exists), whether or not the token was ever valid.
- **One winner.** The owner and the single `installation_bootstrap` row (`id = 1`) are inserted in one transaction. The primary key allows exactly one success on PostgreSQL and H2; a losing concurrent request gets `410`. The row stays when its owner is later deleted (`owner_id` becomes NULL), so setup never reopens. V13 inserts the row for installations that already had users.
- **Web setup page.** Manager Web serves `/setup`. It asks the API for status; when open it shows a form for the token, email and password (token and password fields are masked and cleared after submission, on page hide and on every outcome). It checks the token shape, email and password locally, submits once, and on `201` signs in through the normal `/auth/login` request and opens the overview. A wrong token keeps the form; `410` shows the closed state; any uncertain outcome is never retried automatically and tells the user to try signing in. When closed, the page explains that restarting an empty installation logs a new token.
- **Audit.** The security event filter records `AUTH_BOOTSTRAP` with outcome and status only, never the email or token.

## Configuration

| Environment setting | Default | Effect |
| --- | --- | --- |
| `KEYNEST_BOOTSTRAP_ENABLED` | `true` | `false` generates no token; both routes report closed |

## Limits and residual risk

- Anyone who can read the API log while setup is open can create the owner. If logs are forwarded to shared systems, set `KEYNEST_BOOTSTRAP_ENABLED=false` and create the first owner after mail is configured.
- On an exposed fresh install, whoever presents a valid token first wins. If you see `BOOTSTRAP_CLOSED` and an owner you did not create, stop the API, reset the fresh database and start again.
- The status endpoint reveals whether an installation is empty.
- With the in-memory H2 default profile every restart empties the database, so setup reopens on each start.
- This is the deliberate, bounded exception to the AGENTS.md rule against raw tokens in logs.

## Evidence

- `FirstOwnerBootstrapTest` (migrated H2): single announcement, unverified legacy owner and claim row, closure after success, wrong tokens not invalidating, invalid input keeping the token usable, 60-minute window, disabled and populated installations, owner deletion and restart staying closed, owners created by another path closing creation, two concurrent creations yielding one owner, and V13 closing existing installations.
- `PostgresFirstOwnerBootstrapTest` (PostgreSQL 16, Testcontainers; runs in CI): two concurrent creations yield one owner, and bootstrap stays closed after a restart and after the owner is deleted.
- `BootstrapHttpIntegrationTest`: status, wrong token, creation, sign-in, closure and no-store bodies without token or password.
- `BootstrapLogAndRateLimitHttpIntegrationTest` (default log announcer): the token is logged exactly once and appears nowhere else in the output; wrong tokens reach 429 per client and do not invalidate the real token.
- `CentralAuthenticationHttpIntegrationTest` verifies both routes are catalogued as public.
- `scripts/compose-smoke.py` (packaged and hosted Compose on PostgreSQL, CI): on a fresh installation it reads the token from the API log without printing it. A wrong token gets `403`. The owner is then created, a replay gets `410` and status reports closed. Finally it signs in, stores and lists a first Vault item, and prints the elapsed time since the smoke started; the CI job's own step timings cover checkout, image build and startup (M1 exit evidence for #399).
- `setup.component.spec.ts` (Manager Web): closed state without a form, local validation without requests, single submission followed by the normal sign-in, wrong-token and `410` handling, no automatic retry, and a created owner whose sign-in failed.

Only a uniqueness violation (claim row or email) is treated as a lost race and closes setup; other database errors return a server error and leave setup open until the window ends.

## Rollback

Reverting the code leaves any bootstrapped owner as an existing unverified owner. `installation_bootstrap` is only read by this feature and can stay.
