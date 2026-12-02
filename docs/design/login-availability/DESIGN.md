# Sign-in availability: targeted lockout and password-work admission

**Status:** Implemented — December 2, 2026 (America/Sao_Paulo). §1–3 by #401, §4 by the #395 hashing-admission PR (implementation note: at most two slots per owner, so one owner's own racing requests proceed; the `unknown-peer` fallback is bounded only by the anonymous total). Roadmap M1 closeout (2) / review E2 and E7 / #395. Implemented behavior is documented in [sign-in throttling](../../security/controls/login-throttling.md) and [availability](../../security/controls/availability.md).

## Problem

[Sign-in throttling](../../security/controls/login-throttling.md) bounds guessing for one account regardless of client IP. It keys everything on an HMAC of the normalized email:

- **Targeted lockout (E2).** Five verified failures from any client start a 30-second cooldown for that email, and the cooldown also refuses correct credentials. Anyone who knows an owner's email can repeat this indefinitely from one address.
- **One in-flight attempt per email.** A second concurrent attempt for the same email gets 429, so an attacker who keeps one slow attempt in flight blocks the owner too.
- **Shared hashing budget (E7).** [`PasswordHashingService`](../../security/controls/availability.md) has one non-queued semaphore (default 4 slots) per process. Unauthenticated work (login, signup activation, public password tools) and authenticated work (password change, export and restore re-authentication, owner proofs) compete for it. Distributed unauthenticated traffic can make every signed-in password operation return 503.

The guessing bound for unknown clients stays exactly as today. The change narrows *who* is denied during an attack; the extra guesses available from networks where the owner has signed in are an accepted residual risk (see the bound below).

## Design

### 1. Failure budget per (identity, client)

Count verified failures under a key derived from the identity and the client: `HMAC(processKey, identity || 0x00 || clientBucket)`. `clientBucket` is the address resolved by the existing `ClientIpResolver` (which honors only configured trusted proxies), with IPv6 truncated to its /64 so one host cannot rotate through its own prefix. The threshold, window and cooldown keep today's settings and defaults (5 / 60 s / 30 s). An attacker on one network now locks out only that (identity, network) pair.

### 2. Identity-wide limit for unknown clients

Distributed guessing must stay bounded at today's level. Each identity also keeps one failure count across **all** clients, known and unknown, using the existing `failure-limit`, window and cooldown (5 / 60 s / 30 s by default). When it reaches the limit, the identity enters a cooldown that applies to **unknown clients only**. No new threshold property is added.

A client is *known* for an identity after a successful sign-in from that client bucket. The limiter keeps an HMAC-keyed marker for it with a time-to-live (proposed 30 days), at most 8 markers per identity (the oldest is replaced) and a global table bound. A full marker table stops adding markers; it never refuses a sign-in. Accounts an attacker registers can fill it, after which no new markers are added until entries expire (up to the TTL); this is accepted residual risk. The `unknown-peer` bucket that `ClientIpResolver` returns for an unparseable address never becomes known. Markers are process-local like the rest of the limiter, so a restart makes every client unknown again; that removes only the exception, never the bound.

A known client's failures count toward both its own pair budget and the identity count. A successful sign-in clears only that pair's count and refreshes its marker; it does **not** reset the identity count, so the owner signing in does not hand an attacker a fresh budget.

**Resulting bound per identity and cooldown cycle:** at most `failure-limit` verified failures from all unknown clients together (5 by default, the same as today), plus at most `failure-limit` from each known client bucket the attacker can use (for example by sharing the owner's NAT). Today's limiter allows 5 in total; the difference is the known-bucket term, which requires network position at a place where the owner has signed in successfully.

Pair entries and identity entries are each bounded by the existing `max-entries` (implementation note: one shared bound would have halved today's identity capacity). When a table is full, new unknown clients are refused as today; known clients are still admitted through their marker, so a flood of rotating addresses (for example IPv6 /64s from one /48) can deny new networks but not the owner's known ones.

### 3. In-flight permits

Replace "one attempt in flight per identity" with "one in flight per (identity, client)" plus "at most two in flight per identity". Unknown clients may use only one of the two identity-wide permits, so a known client can always get one.

### 4. Reserved authenticated hashing capacity

Split the existing slots by caller class without adding threads or queues:

- **Authenticated work** (callers that already hold a resolved owner session: password change, session revocation, owner verification requests and proofs, export and restore re-authentication) may use every slot, but at most **one slot per owner at a time**, so a single account cannot hold the reserve. An attacker with several verified accounts could take several slots; that is accepted residual risk, bounded by signup verification and per-client limits.
- **Unauthenticated work** (login, signup activation, public password tools) may use at most `max-concurrent − reserved-authenticated` slots (proposed default reserved 1 of 4).
- **At most `unauthenticated-per-client` unauthenticated slots per client bucket** (proposed default 1; 0 disables the cap). Behind a reverse proxy with no `trusted-proxies` configured, every request appears to come from the proxy, so a cap of 1 would shrink the whole instance to one unauthenticated slot. Operators in that situation must configure trusted proxies (already required for correct rate limiting) or set the cap to 0.

The client bucket is resolved by controllers through `ClientIpResolver` and passed to services as an opaque value, as `VerificationController` already does; services do not depend on `api` types (enforced by ArchUnit).

Refusals keep today's responses: 503 for hashing capacity, 429 with `Retry-After` for sign-in admission, with no change to response bodies.

### Proposed configuration

| Property (environment variable) | Proposed default | Bounds |
| --- | --- | --- |
| `keynest.login-throttle.known-client-ttl-seconds` (`KEYNEST_LOGIN_THROTTLE_KNOWN_CLIENT_TTL_SECONDS`) | 2592000 (30 days) | 0 (disabled) to 7776000 |
| `keynest.login-throttle.max-known-clients` (`KEYNEST_LOGIN_THROTTLE_MAX_KNOWN_CLIENTS`) | 10000 | 1–100000 |
| `keynest.password-hashing.reserved-authenticated` (`KEYNEST_PASSWORD_HASHING_RESERVED_AUTHENTICATED`) | 1 | 0 or more; values above `max-concurrent − 1` are clamped to it |
| `keynest.password-hashing.unauthenticated-per-client` (`KEYNEST_PASSWORD_HASHING_UNAUTHENTICATED_PER_CLIENT`) | 1 | 0 (no cap) or more; values above the anonymous slot count are clamped to it |

Existing properties keep their names, meaning and defaults. Negative values fail startup; values above the bounds are clamped, so with `max-concurrent=1` there is no reserved slot.

## What this does not do

- It does not add a device token, cookie or any new credential. A known client is a network bucket, not a device. Several owners behind one NAT share it, which is weaker than a device proof and is recorded as residual risk.
- An attacker who keeps one slow attempt in flight for an identity still occupies the unknown-client permit, so the owner signing in from a **new** network may get 429 until it completes; known networks keep their own permit.
- It does not make limits shared across replicas. Shared state remains M2 work (review E3).
- It does not stop a distributed attacker from saturating the *unauthenticated* hashing budget. That still needs ingress limits and deadlines, as [availability controls](../../security/controls/availability.md) already state.
- It does not change account enumeration behavior, registration, the dummy-hash path for unknown accounts or any response body.

## Evidence required for the implementation PR

- Deterministic monotonic-clock tests: pair threshold and cooldown, identity limit across clients (including known-client failures counting toward it), success not resetting the identity count, known-client exception and its expiry, per-identity marker cap, full marker table never refusing sign-in, `unknown-peer` never becoming known, shared `max-entries` behavior, IPv6 /64 bucketing, in-flight permit limits for known and unknown clients, idempotent permit completion.
- Hashing tests: reserved slot available to authenticated work while unauthenticated work is saturated; one authenticated slot per owner; per-client unauthenticated cap and its 0 setting; release on failure.
- HTTP tests through the existing trusted loopback test proxy: a second network can still sign in while the first is in cooldown; a known client signs in during an identity-wide cooldown; an unknown client is refused.
- Updated [login throttling](../../security/controls/login-throttling.md), [availability](../../security/controls/availability.md), threat model T01/T09, operator configuration docs and CHANGELOG.

## Rollback

Reverting the implementation restores identity-only keys and the single shared budget. No data, schema, key or session format is involved; new properties become unused.

## References

- [Source, product and market review](../2026-12-02-source-product-market-review.md), findings E2 and E7
- [OWASP authentication throttling](https://cheatsheetseries.owasp.org/cheatsheets/Authentication_Cheat_Sheet.html#login-throttling)
- [NIST SP 800-63B-4, rate limiting](https://pages.nist.gov/800-63-4/sp800-63b.html)
