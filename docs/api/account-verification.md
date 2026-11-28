# Verified-email account activation

Unreleased implementation under #345 / #338 and accepted [ADR-0021](../architecture/decisions/ADR-0021-verified-email-activation.md). This is not v0.1.1 behavior or a release/deployment decision. [Application transactions](../architecture/account-verification-use-cases.md) merged through #344; this slice supplies HTTP, Web and configured worker wiring.

All paths use `/api/v1`, strict `application/json`, fixed no-store responses and the existing exact-origin CORS/trusted-client rules. Unknown/duplicate fields, nested or nonstring values, additional documents and query parameters are rejected. Credentials belong only in the bounded POST body. Declared and unknown-length streams have the same byte ceilings.

| POST path | Access | Exact body fields | Byte ceiling | Success |
| --- | --- | --- | --- | --- |
| `/auth/registrations/request` | Public | `email` | 4096 | Generic 202 |
| `/auth/registrations/activate` | Public | `token`, `newPassword` | 409600 | Empty 204; no bearer, cookie or account identifier |
| `/account/email-verification/request` | Current bearer | `currentPassword` | 409600 | Generic 202 |
| `/account/email-verification/confirm` | Same initiating bearer | `token` | 4096 | Empty 204; existing session retained |

The generic body is `{"message":"If this address can be used, a verification link will arrive. Check your inbox or try again later."}`. Known/unknown addresses and recipient suppression receive the same body; admission performs no synchronous account lookup or SMTP. No recipient cooldown or delivery result is returned. Client/global exhaustion is fixed 429 `VERIFICATION_BUSY`; capacity or unavailable/invalid mail is 503 `VERIFICATION_UNAVAILABLE`. Missing/invalid sessions are 401, failed current-password proof 403, unsupported stored owner address 422. Invalid/expired/used/replaced/wrong-purpose or wrong-session proof is fixed 400 `VERIFICATION_LINK_INVALID`. Input/password validation uses 400 `INVALID_REQUEST`; oversized bodies use 413 `REQUEST_TOO_LARGE`. Responses never include parser, provider or database causes. Route-level admission may refuse a request before the controller.

Tokens are exactly 43 base64url characters. New passwords are nonblank, at least fifteen Unicode code points and at most 32768 UTF-16 units; no trimming or normalization occurs. Confirmation is local to the browser. The [mailbox policy](../operators/verification-mail.md#supported-addresses-and-links) narrows new signup syntax without changing legacy login or rewriting identifiers. Existing-owner recipient/owner/session binding is selected exclusively by server authority.

## Web behavior

Signup collects only email. The fixed HTTPS `/verify-email` link carries purpose/proof in its fragment. Bootstrap removes it with history replacement before Angular routing; same-document popstate/hash changes are intercepted too. Query-bearing, malformed, extra-field or wrong-route proof is refused and cleared. History replacement failure stops normal operation. Proof stays in transient memory for at most ten minutes, never router state, browser storage, markup, logs or telemetry. Strings/JVM/browser internals cannot promise forensic erasure.

Loading/previewing GET/HEAD never submits, consumes or creates a session. New activation requires explicit password choice/confirmation and submission; ordinary sign-in follows. Existing-owner confirmation requires the initiating tab/session; a missing/replaced session needs a new request from Account. Password inputs clear before HTTP work and on conceal/cancel/navigation; proof clears on cancel, pagehide, destruction, expiry, session change or uncertain completion. There is no automatic request retry. An uncertain activation may have committed: try ordinary sign-in with the chosen password. An uncertain owner confirmation requires checking Account before requesting another link.

The production confirmation page uses locally bundled OFL fonts and self-only font/style resource origins, no analytics or external font requests. Both supported host roots and generated response metadata add `Cache-Control: no-store`; the portable proxy must do so too. This reduces browser caching across the Web bundle and may increase repeat-load bandwidth. Restrictive CSP, no-referrer and framing controls remain. Development `ng serve`, arbitrary host injections, browser extensions and actual ingress behavior retain their separate limitations/review.

## Worker, recovery and evidence

Only a complete valid [SMTP configuration](../operators/verification-mail.md) creates a dedicated one-thread poller. It begins one second after application readiness and waits one second after each attempt. No configuration/health probe sends mail. Eligible queued work may send automatically after readiness; configuration is therefore an operational enablement decision. Shared database admission/claim budgets, one committed claim per generation, the thirty-second lease and fifteen-second SMTP attempt apply. Shutdown interrupts the poller and closes adapter transport; committed claims are never replayed. Explicit bounded resend is recovery after loss/ambiguity.

No new schema, account merge/recovery, password reset, session transport, key/envelope, OIDC or export/restore action code is introduced. Direct `/auth/register` stays 410. Missing mail keeps fresh onboarding unavailable and preserves existing-owner access. Roll back with a compatible build retaining V8/V9 eligibility and direct-signup retirement; stop workers/traffic while switching matched API/Web and do not restore a database merely to undo a binary. A real database restore must execute the [stopped-writer invalidation procedure](../operators/database-migrations.md#restore-authority-invalidation-v9-and-later) before traffic or delivery resumes.

Tests distinguish three boundaries: HTTP/domain authority; an ephemeral-certificate loopback TLS SMTP-to-HTTP journey; and browser flows with guarded digest-only disposable database proof fixtures. None establishes delivery to a real mailbox. Record exact-SHA Java/PostgreSQL/Angular/Compose/browser outcomes on the PR. Real selected-service/mailbox receipt, actual deployment/recovery, H1/T01/M1 and #328 remain separate evidence and decisions.
