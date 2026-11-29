# Credential parser foundation — implementation draft

The maintainer approved the #352 / PR #353 cookie/CSRF contract on November 29, 2026. Its merge is pending because GitHub Actions reported startup_failure without jobs and rejected the unchanged-source retry. This independent #354 implementation draft is stacked on that reviewed source; it is not ready for merge.

## Code scope

An unwired package-private edge parser classifies a single candidate channel and returns only the existing SHA-256 lookup digest. It handles canonical 32-byte bearer, browser-session and bootstrap credentials; rejects duplicate/mixed recognized credentials and header controls; and enforces the 512-character Authorization and aggregate 8 KiB Cookie budgets before parsing. Multiple Cookie fields include the two-character coalescing separator in that budget. Existing bare-token and case-insensitive Bearer-prefix inputs remain represented. Parsing a candidate is not authentication: future wiring must recheck persisted transport, expiry and owner, including fresh transaction boundaries.

The existing pure `SessionTokenDigest` helper becomes public for reuse by the API edge, without changing its algorithm or public HTTP behavior. Candidate string output is fixed/redacted. Decoded credential bytes are cleared. No parser/handler logs or returns usable credentials, and tests generate random values only in process memory and report booleans/fixed messages.

There is no filter/controller registration, HTTP route, cookie issuance, CSRF repository, mode/default switch, database migration or dependency addition in this slice. Existing request paths continue through the unchanged authentication flow. The bounded shared CSRF repository, framework adapter, transport-bound owner verification, HTTPS cookie lifecycle and rollout/recovery gates remain later implementation work under the [approved contract](COOKIE_RUNTIME_CONTRACT.md).

## Verification still required

Eleven unit cases are written for absence/unrelated cookies, channel separation/digest compatibility/redaction, retained bearer forms, duplicate and folded Authorization, duplicate recognized cookies across fields, mixed credentials, canonical lengths/padding bits/quoting/whitespace, field combinations, controls/non-ASCII, size boundaries and null input. These are source only: **not compiled or executed** in this unavailable execution environment. Static source inspection does not replace those tests.

Before marking the draft ready: merge #353 after its required checks, retarget/rebase this slice, run formatting and Java 21/25 tests with coverage/static analysis, verify no new unreviewed findings, and run the relevant full required CI. Do not weaken a check or infer a pass from existing main. Runtime/security merge still requires review of this new diff. Manual, real-email and actual ingress acceptance remain deferred; H1/T01/T02/M1 stay open.
