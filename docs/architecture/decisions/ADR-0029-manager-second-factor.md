# ADR 0029 — Manager second factor: authenticator codes and recovery codes

## Status

**Accepted** — December 16, 2026 (America/Sao_Paulo), #537, owner decision D25 ([roadmap §7](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions)). Proposed the same day (#45). Roadmap Phase 7B item C5, promoted into M2 by maintainer decision D3; review finding P4 ([December 2 review](../../design/2026-12-02-source-product-market-review.md)). Acceptance fixes the design below; it is not evidence of implementation. Implementation is a new feature (M-a) that changes authentication (M-b), so each build PR gets the full review and needs the owner's yes before it merges (D17). **Built December 16:** API #538, browser sign-in and Web #539, docs and the operator recovery scripts in build step 3 ([operator page](../../operators/second-factor.md)).

**Owner decision, December 16, 2026 (D25).** Asked whether to accept this ADR with the maintainer's four suggestions, the owner answered: "Accept ADR-0029". So:
1. The second factor is **optional for each account**: the owner turns it on in Account. No installation setting forces it in this slice.
2. **Recovery** uses ten single-use recovery codes shown once at setup. If the owner loses both the authenticator and the codes, the operator removes the second factor with one documented database statement; the account and the Vault are kept.
3. Sign-in asks for the code. **Turning the second factor off and making new recovery codes** ask for the password and a current code. Every other sensitive action (export, restore, password change, sign out everywhere, batch delete) keeps asking for the password only.
4. **Build after acceptance**, without waiting for the M1 exit. This revises the timing in D3; the only M1 item left is the owner's Firefox walkthrough on #278, which this work does not touch.

## Context

The Manager signs in with an email and an account password only. Every comparable manager offers a second factor for its own sign-in, and the December 2 review lists it as a table-stakes gap (P4). A stolen or guessed account password today gives full access to the Vault: reveal, export and restore all accept the same password.

What exists already:

| Piece | Where | Relevance |
| --- | --- | --- |
| Password sign-in for bearer and browser sessions | `POST /api/v1/auth/login`, `POST /api/v1/browser/login` (ADR-0007, ADR-0022) | Both need a second step |
| Shared sign-in budgets and known networks | ADR-0027 §3, T01 | Failed codes should count the same way |
| Per-user data keys, rotation, compromise procedure | ADR-0026 | Can seal the authenticator secret |
| Fixed security events in the log and the database | ADR-0009, ADR-0027 §7 | New fixed actions |
| Fresh password proof for export, restore, password change, sign out everywhere, batch delete | ADR-0013, ADR-0015, ADR-0017, ADR-0018, T23 | Unchanged by question 3 |
| No account recovery | ADR-0017: "Recovery semantics stay unchanged" | A lost authenticator needs a defined path |

Email is not a second factor here. NIST SP 800-63B-4 disallows email as an out-of-band authenticator, and ADR-0021 makes no MFA claim for verified email.

## Decision

### 1. Authenticator codes (TOTP)

- Time-based one-time codes as RFC 6238 specifies, with the defaults that authenticator apps expect: HMAC-SHA-1, six digits, 30-second steps. RFC 4226 Appendix A explains why HOTP's use of HMAC-SHA-1 stays sound; other choices break common apps.
- The secret is 20 random bytes from `SecureRandom` (RFC 4226's recommended length), shown to the owner once during setup as a QR code and as Base32 text.
- A code is accepted for the current step and one step either side (about 90 seconds), using the API server's clock. The operator page tells operators to keep the clock synchronized.
- **No replay.** The account stores the last accepted step. A code for that step or an earlier one is refused, even inside the window.
- The code check is written in the API with the JDK's `Mac`, against the RFC 6238 test vectors. No new cryptographic primitive and no new Java dependency.

### 2. Setup, status and removal

All routes are owner-scoped from the session, work with bearer and browser sessions (CSRF-protected like other POSTs), join `RATE_LIMITED_POSTS` and answer `Cache-Control: no-store`.

| Route | Needs | Does |
| --- | --- | --- |
| `GET /api/v1/account/second-factor` | Session | Says whether it is on, when it was turned on and how many recovery codes are left. Never the secret |
| `POST …/second-factor/setup` | Session and the account password | Creates a pending secret (sealed, section 4), returns it as an `otpauth://` URI and Base32 text. A new setup replaces an earlier pending one. Pending setups expire after 10 minutes |
| `POST …/second-factor/confirm` | Session and a code from the pending secret | Turns the second factor on, returns ten recovery codes once, and signs out every other session of the owner (they were created with the password alone). The acting session stays |
| `POST …/second-factor/recovery-codes` | Session, the account password and a current code | Replaces all recovery codes and returns the new ones once |
| `POST …/second-factor/disable` | Session, the account password and a current code or a recovery code | Turns it off and deletes the secret and the codes. Sessions stay |

A pending secret never satisfies sign-in. Confirming proves the owner's app holds the secret before anything depends on it.

### 3. Sign-in in two steps

- When the account has the second factor on, a correct password no longer issues a session. Both sign-in routes answer `200` with `{"secondFactorRequired":true,"challenge":…,"expiresAt":…}` and nothing else.
- The challenge is 256 random bits, single use, valid for 5 minutes and for 5 code attempts. The database keeps only its SHA-256 digest, the owner, the session transport that started it and the password hash it was issued against, shared by every instance like restore plans (ADR-0027 §4).
- `POST /api/v1/auth/login/second-factor` and `POST /api/v1/browser/login/second-factor` take `{challenge, code}` or `{challenge, recoveryCode}`. Under the owner lock they re-check that the account is still eligible, the password hash is unchanged and the challenge is live and of the same transport, then consume the challenge and issue the session exactly as a password-only sign-in does today. A browser challenge can only finish on the browser route, and a bearer one only on the bearer route.
- A wrong code counts one attempt on the challenge and one failure in the shared per-identity sign-in budget (ADR-0027 §3), so guessing codes across new challenges is bounded the same way as guessing passwords, and the known-network rule (#395) still protects the owner from lockout. After 5 wrong codes the challenge is gone and the password is needed again, which costs Argon2 work each time.
- Failures answer with one generic `401` that does not say whether the challenge, the code or the account was the problem.
- Scripts that sign in to the Manager API with a password stop working once their owner turns the second factor on. The user guide says so; scoped tokens for scripts are C8.

### 4. Storage

A new migration adds three tables. None of them holds a usable secret in the clear.

| Table | Holds |
| --- | --- |
| `account_second_factor` | Owner (primary key), state (`pending` or `active`), the secret sealed with Seal v2, the last accepted step, created, confirmed and pending-expiry times |
| `account_recovery_codes` | Owner, SHA-256 digest of each code, used time |
| `second_factor_challenges` | SHA-256 digest of the challenge, owner, transport, a digest of the password hash it was issued against, attempts left, expiry |

- **The secret is sealed** like a Vault item: with the owner's data key when the keyring is on, with the environment key when it is off, under its own AAD (`keynest:second-factor:v1`, the owner ID and the row's version), so it cannot be swapped with an item or another owner's secret. Data key rotation, its background reseal and the compromise procedure (ADR-0026) reseal it with the owner's items. It is not part of a Vault export or restore.
- **Recovery codes** are 16 characters from a 32-letter alphabet without look-alike letters, shown as four groups of four (80 bits each). At that length a plain SHA-256 digest cannot be searched offline, so no hashing work or server key is needed. Comparison is constant time; a used code is marked in the same transaction that issues the session. The Web warns when three or fewer are left.
- Expired challenges and pending setups are removed by a scheduled cleanup that runs on one instance (ADR-0027 §6).

### 5. Recovery when everything is lost

- With a recovery code, sign-in works as with an authenticator code (section 3), and the Account page then offers to set up a new authenticator.
- If the owner has lost both, the operator runs one documented statement in a transaction that deletes the owner's rows in the three tables and every session of the owner. The account, its password and its Vault are kept. The operator guide gives the statement for PostgreSQL and H2 and says to confirm the person's identity out of band first. Build step 3 ships both as reviewed scripts under `apps/manager-api/src/main/resources/recovery/`; the PostgreSQL one takes the owner row lock and refuses an address that is not one account, or an account without a second factor, before deleting anything.
- No special code or file protects this step, because anyone who can write the database can already remove the rows. The second factor protects against a stolen or guessed password, not against a database writer; the threat model says so.
- There is no email reset of the second factor (see Context).

### 6. Events

Fixed actions for ADR-0009 and the `security_events` table (ADR-0027 §7), with the account ID for signed-in requests and finished sign-ins only (D23, as amended in ADR-0027) and never a code, challenge, secret or count: `SECOND_FACTOR_SETUP`, `SECOND_FACTOR_ENABLE`, `SECOND_FACTOR_DISABLE`, `SECOND_FACTOR_RECOVERY_CODES`, `AUTH_SECOND_FACTOR` (success or rejected, and whether a recovery code was used).

### 7. Manager Web

- **Account** gets a **Two-step sign-in** section: turn on (password, then the QR code with the Base32 text beside it, then a code to confirm, then the ten recovery codes with Copy and Download and a box the owner ticks to say they saved them), status with codes left, new recovery codes, and turn off.
- The QR code is drawn in the browser from the `otpauth://` URI by one pinned, maintained library, chosen in the Web build PR with its own dependency review. Build step 2 chose `qrcode-generator` 2.0.4 (MIT, no dependencies, ESM with types, maintained since 2014), pinned exactly; it was read from its published package before use (no `eval`, network or DOM access), and Keynest draws its modules as one SVG path without `innerHTML`. The URI and the codes live only in the page's memory and are cleared when the step closes, like a revealed password.
- The sign-in dialog gets a second step for the code, with **Use a recovery code** as the other way in. It keeps the challenge only in memory; a reload starts again from the password.

### 8. Threat model

- **T01** gains: a stolen or guessed password no longer signs in when the second factor is on. Residual risk: phishing a live code, malware on the owner's device, and an operator or database writer removing the second factor.
- New row **T25, second factor**: code guessing (bounded by section 3), code replay (last accepted step), secret theft from the database (sealed; useless without the keyring or environment key), recovery code theft from the database (80-bit digests), clock drift (operator guidance), a database rollback that restores an older secret or step (a database writer, as T05 already covers).
- Not changed: an existing session keeps working until it expires or is revoked; the second factor guards sign-in, not each request.

### 9. Build order

1. **API**: the tables, setup, confirm, status, the two-step bearer sign-in, recovery codes, turning off, events, cleanup, and the keyring reseal hooks. M-b with negative tests for replay, wrong transport, password changed mid-challenge, expired and exhausted challenges, budget counting and a used recovery code.
2. **Browser sign-in and Web**: the browser second step, the Account section and the sign-in dialog step, with the isolated HTTPS browser fixture covering both transports. M-b.
3. **Docs**: user guide, operator guide (clock, recovery statement), threat model, events, roadmap. Docs only (D16, D17).

## Alternatives not chosen

- **Required for every account by an installation setting.** Useful later for teams; in a self-hosted single-owner install it mostly adds lockout risk. Can be added without changing this design.
- **Remember this browser for 30 days.** Adds a long-lived token beside the session. Left out of this slice.
- **Passkeys (WebAuthn).** Stronger against phishing, but a larger design: public keys (D11 asks for a post-quantum path), origin binding with split-origin installs, and recovery. A later ADR. TOTP uses no public key, so D11 does not apply here.
- **Email or SMS codes.** Not authenticators under NIST SP 800-63B-4 (email) or restricted (SMS); not offered.
- **A one-time code file in the state directory for the operator reset.** It would not stop a database writer, and the Render test deployment has no persistent disk.
- **Hashing recovery codes with Argon2.** Not needed at 80 bits, and it would multiply hashing work per sign-in attempt.

## Consequences

- An owner can protect sign-in against a stolen or guessed password, with a defined way back if the phone is lost.
- Scripts that sign in with a password must stay on accounts without the second factor until scoped tokens (C8) exist.
- The API's clock becomes part of sign-in.
- The keyring's reseal paths gain one more kind of sealed row.

## References

- [RFC 6238](https://www.rfc-editor.org/rfc/rfc6238) TOTP, [RFC 4226](https://www.rfc-editor.org/rfc/rfc4226) HOTP.
- [NIST SP 800-63B-4](https://pages.nist.gov/800-63-4/sp800-63b.html), authenticator types and rate limiting.
- [OWASP Multifactor Authentication Cheat Sheet](https://cheatsheetseries.owasp.org/cheatsheets/Multifactor_Authentication_Cheat_Sheet.html).
