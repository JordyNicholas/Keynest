# Credential parser foundation — accepted implementation

The maintainer approved #354 / PR #355 on November 29, 2026, after accepting the #352 / PR #353 design. #355 merged at `968413175facb0785fa6a26179dfdc53a3759bbf`, matching the reviewed head `7a44ee28495918165f5e2a75d0cf6225eb673e1d` and tree `0f72cba2eb4626b30d5b2d24b7ee6777e23edd74`. The parser remains unwired.

## Code scope

An unwired package-private edge parser classifies a single candidate channel and returns only the existing SHA-256 lookup digest. It handles canonical 32-byte bearer, browser-session and bootstrap credentials; rejects duplicate/mixed recognized credentials and header controls; and enforces the 512-character Authorization and aggregate 8 KiB Cookie budgets before parsing. Multiple Cookie fields include the two-character coalescing separator in that budget. Existing bare-token and case-insensitive Bearer-prefix inputs remain represented. Parsing a candidate is not authentication: future wiring must recheck persisted transport, expiry and owner, including fresh transaction boundaries.

The existing pure `SessionTokenDigest` helper becomes public for reuse by the API edge, without changing its algorithm or public HTTP behavior. Candidate string output is fixed/redacted. Decoded credential bytes are cleared. No parser/handler logs or returns usable credentials, and tests generate random values only in process memory and report booleans/fixed messages.

There is no filter/controller registration, HTTP route, cookie issuance, CSRF repository, mode/default switch, database migration or dependency addition in this slice. Existing request paths continue through the unchanged authentication flow. The bounded shared CSRF repository, framework adapter, transport-bound owner verification, HTTPS cookie lifecycle and rollout/recovery gates remain later implementation work under the [approved contract](COOKIE_RUNTIME_CONTRACT.md).

## Verification conditions

Eleven unit cases cover absent/unrelated cookies, channel/digest separation and redaction, retained bearer forms, duplicate/folded Authorization, duplicate recognized cookies, mixed credentials, canonical encodings and padding bits, controls, size boundaries and null input. They were initially authored without an executor. The first CI attempt stopped at formatting; the four reported test-layout corrections changed no behavior.

Final-source [CI 46254620567](https://github.com/JordyNicholas/Keynest/actions/runs/46254620567) passed all seven application checks on attempt 3 and [dependency matching 46254620566](https://github.com/JordyNicholas/Keynest/actions/runs/46254620566) passed on attempt 1. The original JDK 21 Maven metadata HTTP 429 and the later #328 action-not-observed browser timeout remain recorded; bounded failed-job-only retries passed on unchanged source, without establishing a browser cause. Each JDK ran 471 Manager tests with zero skips, including the eleven parser cases; all four browser topology/motion journeys passed. Both analysis gates reported zero unreviewed findings; coverage floors passed.

Post-merge [main CI 46262504940](https://github.com/JordyNicholas/Keynest/actions/runs/46262504940) and [dependency checks 46262504961](https://github.com/JordyNicholas/Keynest/actions/runs/46262504961) passed on attempt 1. The #356 [shared-state candidate](SHARED_CSRF_STATE.md), framework adapter, real cookie/HTTPS lifecycle and rollout remain separate work; manual, real-email and actual ingress acceptance stay deferred. H1/T01/T02/M1 remain open.
