# Credential parser foundation — implementation candidate

The maintainer approved the #352 / PR #353 contract on November 29, 2026. This independent #354 candidate builds on that reviewed source. At first publication the contract merge was blocked by GitHub Actions startup failures and a rejected rerun, and the workspace executor was unavailable. An identical-tree commit subsequently started new checks. Current readiness and exact-source execution evidence belong in PR #355; initial source inspection is not compilation or test evidence.

## Code scope

An unwired package-private edge parser classifies a single candidate channel and returns only the existing SHA-256 lookup digest. It handles canonical 32-byte bearer, browser-session and bootstrap credentials; rejects duplicate/mixed recognized credentials and header controls; and enforces the 512-character Authorization and aggregate 8 KiB Cookie budgets before parsing. Multiple Cookie fields include the two-character coalescing separator in that budget. Existing bare-token and case-insensitive Bearer-prefix inputs remain represented. Parsing a candidate is not authentication: future wiring must recheck persisted transport, expiry and owner, including fresh transaction boundaries.

The existing pure `SessionTokenDigest` helper becomes public for reuse by the API edge, without changing its algorithm or public HTTP behavior. Candidate string output is fixed/redacted. Decoded credential bytes are cleared. No parser/handler logs or returns usable credentials, and tests generate random values only in process memory and report booleans/fixed messages.

There is no filter/controller registration, HTTP route, cookie issuance, CSRF repository, mode/default switch, database migration or dependency addition in this slice. Existing request paths continue through the unchanged authentication flow. The bounded shared CSRF repository, framework adapter, transport-bound owner verification, HTTPS cookie lifecycle and rollout/recovery gates remain later implementation work under the [approved contract](COOKIE_RUNTIME_CONTRACT.md).

## Verification conditions

Eleven unit cases cover absent/unrelated cookies, channel/digest separation and redaction, retained bearer forms, duplicate/folded Authorization, duplicate recognized cookies, mixed credentials, canonical encodings and padding bits, controls, size boundaries and null input. They were authored without an execution workspace. The first CI attempt stopped at formatting; its four reported test-layout changes were applied without changing behavior. No pass is inferred from publishing or reading back source.

Before merge, land the contract dependency, verify the final diff, pass formatting and Java 21/25 tests with coverage/static analysis, require zero unreviewed findings and complete required CI/dependency matching on the exact candidate. PR #355 records actual execution outcomes and unsupported boundaries. Keep this candidate unmerged until these checks pass and the new runtime/security diff is reviewed. The shared CSRF repository, real cookie/HTTPS lifecycle and rollout remain later work; manual, real-email and actual ingress acceptance stay deferred. H1/T01/T02/M1 remain open.
