# Account-identifier sign-in throttling

Roadmap M1 H2 / #298; targeted-lockout mitigation M1 closeout / #395 ([design](../../design/login-availability/DESIGN.md)). The client/route limiter alone permits independent attempts from different peers; this layer bounds attempts for one normalized email regardless of their client IP, while a network where the owner has signed in successfully keeps working during an attack from elsewhere. It complements the [password-work mitigation](login-verification.md) and existing shared Argon2 budget. Exact candidate results belong on the issue/PR; configuration or test source alone is not runtime evidence.

## Admission and failure accounting

Register and login now trim/lowercase email using `Locale.ROOT`, avoiding a server-locale-dependent identifier key. Admitted lookups still use the existing case-insensitive repository method. No existing address is rewritten or migrated; unusual legacy locale-dependent addresses retain their stored values and need separate compatibility evaluation. Blank credentials and login identifiers above the existing 320-character account bound receive the generic pre-lookup 401. This is not a new email-verification or registration-enumeration policy.

Before lookup, both existing and absent normalized identifiers use the same admission rule. The controller passes the client address resolved by `ClientIpResolver` (trusted proxies only); IPv6 addresses are grouped by /64. Internal callers without a resolved client share one `unknown-peer` bucket.

Two budgets apply, each with the same failure limit, window and cooldown:

- **Pair budget**, per (identifier, client bucket). Reaching it cools down that pair only.
- **Identity budget**, per identifier across all clients, counting failures from every client. Reaching it cools down the identifier for **unknown** clients only.

A client bucket becomes **known** for an identifier after a successful sign-in from it. Markers expire after `known-client-ttl-seconds`, at most 8 are kept per identifier (the oldest is replaced), the `unknown-peer` bucket never becomes known, and a full marker table stops adding markers without refusing any sign-in. A success clears only its own pair's count; it never resets the identity count, so an owner signing in does not give an attacker a fresh budget.

The resulting bound per identifier and cooldown cycle is `failure-limit` verified failures from all unknown clients together (unchanged from #298), plus `failure-limit` from each known bucket an attacker can use, for example by sharing the owner's NAT.

One attempt may be in flight per (identifier, client bucket), and at most two per identifier; unknown clients share one of those two. A refused concurrent attempt returns generic 429 with Retry-After 1, without queueing or reading account state. Every admitted nonblank attempt continues to verify one real/dummy hash through shared Argon2 capacity. Credential failures are counted after verification. Reaching the threshold starts a fixed cooldown; rejected requests do not extend it. Cooldown expiry permits a fresh failure window even if the earlier observation window had time remaining. An expired observation window resets a below-threshold count.

Successful verification and session creation clear only that (identifier, client bucket) pair's failure history; the identifier-wide count is kept. Service-level repository/verifier/session exceptions release admission without recording a password failure or erasing previous failures. The limiter is outside database durability: it is not transactional state, and a later transaction commit failure can follow a cleared successful attempt. It grants no authentication/session permission. Every permit is idempotently completed/released; active entries are never pruned, so an old completion cannot erase a newer reservation. Request disconnect is not a promise that server work stopped; active admission remains until the service exits. Operators still need database/request deadlines.

## Configuration and bounds

| Environment setting | Default | Accepted range |
| --- | --- | --- |
| `KEYNEST_LOGIN_THROTTLE_FAILURE_LIMIT` | 5 verified failures | 1–100 |
| `KEYNEST_LOGIN_THROTTLE_WINDOW_SECONDS` | 60 seconds | 1–3600 |
| `KEYNEST_LOGIN_THROTTLE_COOLDOWN_SECONDS` | 30 seconds | 1–3600 |
| `KEYNEST_LOGIN_THROTTLE_MAX_ENTRIES` | 10000 entries in each of the pair and identity tables | 1–100000 |
| `KEYNEST_LOGIN_THROTTLE_KNOWN_CLIENT_TTL_SECONDS` | 2592000 (30 days); 0 disables known clients | 0–7776000 |
| `KEYNEST_LOGIN_THROTTLE_MAX_KNOWN_CLIENTS` | 10000 markers | 1–100000 |

Settings bind under `keynest.login-throttle`. Invalid settings fail startup. These controls remain enabled independently of `keynest.rate-limit.enabled`; disabling the client limiter does not disable account admission. There is no durable account-lock flag or unlock/bypass endpoint. Correct credentials are also refused during a cooldown that applies to the request: the pair's own cooldown, or the identifier cooldown for a client that is not known.

Time comes from a monotonic process clock. Retry-After rounds positive remaining seconds up; responses carry no-store and fixed generic guidance, never the target email, existence, failure count or state classification. A full pair or identity table fails closed for unknown clients with the same 429 and Retry-After 1, while known clients are still admitted (their entries are bounded by the marker table); a complete inactive-expiry scan runs at most once a second when capacity is needed. Direct access can reclaim its own expired entry immediately. No active entry is evicted or silently replaced to admit another identifier.

The bounded pair and identity tables hold HMAC-SHA-256 keys, failure counters/timestamps and in-flight counters; the bounded marker table holds HMAC-SHA-256 pair keys and success timestamps. A fresh random process key is distinct from vault/session/provider keys, never persisted/exported/logged, and uses standard JCA HMAC. UTF-8/digest scratch arrays are cleared best-effort. No raw identifier, candidate password, user row, bearer or request body is stored in limiter entries; Java/runtime copies outside those owned buffers cannot be reliably erased. No new metric/log fields or dependency are introduced.

## Limits, recovery and rollout

An attacker can still force an identifier into cooldown for **unknown** clients, so an owner signing in from a new network waits for the cooldown; networks where the owner signed in before keep working (#395). Markers are process-local and reset on restart, which removes only the exception, never the bound. Behind a reverse proxy without `KEYNEST_RATE_LIMIT_TRUSTED_PROXIES`, every client looks like the proxy, so the known-client exception helps nobody or everybody behind it; configure trusted proxies. An attacker holding one slow in-flight attempt can delay an owner on a new network. Accounts an attacker registers can fill the marker table, after which no new markers are added until entries expire. A full table or stalled in-flight work can also deny other sign-ins. Both are documented availability limits; do not describe the table or hashing budget as distributed protection. Entries, counts and the process key reset on restart, and independent replicas have independent budgets. Retain client/route controls, correctly configured trusted proxies, ingress limits/deadlines and shared edge/account controls for a multi-replica deployment. Avoid excessively high thresholds or long lockouts without observed capacity/UX evidence. There is no measured production throughput or constant-time claim.

No DB/schema/key/hash/session format changes are required. Apply matching application/configuration, keep current sessions valid, and verify failure/cooldown/recovery through the intended ingress using disposable identities. Rollback removes this admission/configuration layer and restores the prior service wiring, reopening the multi-client guessing gap; it requires no data migration and must not alter the existing client limiter or Argon2 budget. No registration behavior, provider call, public deployment, release or cookie migration is enabled by this change. Registration still discloses duplicate emails pending the maintainer's separate decision; T01 and remaining H1 gates stay open.

## Verification contract

Deterministic monotonic-clock tests cover threshold/expiry boundaries, cooldown independent of the observation window, no extension on rejection, success clearing, infrastructure/cancel cleanup, full-table recovery, non-eviction of active entries, idempotent/stale permits, concurrent admission, clock wrap and invalid bounds/identifiers. Service tests cover verifier/repository/session errors and locale invariance. Real HTTP tests use separately resolved clients through an explicitly trusted loopback test proxy: changing IP cannot reset known/unknown identifier budgets; correct credentials are refused during cooldown; other identities and successful-reset behavior remain available; the original client limiter still applies. This test-only proxy trust does not change production proxy settings. Existing Java, PostgreSQL, both Compose checks and all four real browser lifecycle/file cases remain required.

See the consolidated [availability controls](availability.md) for client/route table saturation, shared password-work denial across owners, ingress deadlines and the source/test evidence boundary. This does not change the identifier-specific semantics above.

## Primary guidance

- [OWASP authentication throttling and lockout tradeoffs](https://cheatsheetseries.owasp.org/cheatsheets/Authentication_Cheat_Sheet.html#login-throttling)
- [Accepted browser transport](../../architecture/decisions/ADR-0007-session-token-storage-and-browser-transport.md)
- [Deployment controls](../../operators/deployment.md)
