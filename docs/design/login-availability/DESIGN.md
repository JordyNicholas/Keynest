# Sign-in availability: targeted lockout and password-work admission

**Status:** Proposed — December 2, 2026 (America/Sao_Paulo). Roadmap M1 closeout (2) / review E2 and E7 / #395. This document describes the intended change to sign-in throttling and shared password-work capacity. It does not change code, configuration or behavior; implementation is a separate, security-sensitive PR.

## Problem

[Sign-in throttling](../../security/controls/login-throttling.md) bounds guessing for one account regardless of client IP. It keys everything on an HMAC of the normalized email:

- **Targeted lockout (E2).** Five verified failures from any client start a 30-second cooldown for that email, and the cooldown also refuses correct credentials. Anyone who knows an owner's email can repeat this indefinitely from one address.
- **One in-flight attempt per email.** A second concurrent attempt for the same email gets 429, so an attacker who keeps one slow attempt in flight blocks the owner too.
- **Shared hashing budget (E7).** [`PasswordHashingService`](../../security/controls/availability.md) has one non-queued semaphore (default 4 slots) per process. Unauthenticated work (login, signup activation, public password tools) and authenticated work (password change, export and restore re-authentication, owner proofs) compete for it. Distributed unauthenticated traffic can make every signed-in password operation return 503.

The guessing bound must stay at least as strong as today. The change only narrows *who* is denied when an attack happens.

## Design

### 1. Failure budget per (identity, client)

Count verified failures under a key derived from the identity and the client: `HMAC(processKey, identity || 0x00 || clientBucket)`. `clientBucket` is the address resolved by the existing `ClientIpResolver` (which honors only configured trusted proxies), with IPv6 truncated to its /64 so one host cannot rotate through its own prefix. The threshold, window and cooldown keep today's settings and defaults (5 / 60 s / 30 s). An attacker on one network now locks out only that (identity, network) pair.

### 2. Identity-wide ceiling with a known-client exception

Distributed guessing across many clients must stay bounded. Each identity also keeps a failure count across all clients, with a higher threshold (proposed default 20 in the same window). When it is reached, the identity enters a cooldown that applies to **unknown clients only**.

A client is *known* for an identity after a successful sign-in from that client bucket. The limiter keeps an HMAC-keyed marker for it, bounded by its own table size and a time-to-live (proposed default 30 days). Markers are process-local like the rest of the limiter, so a restart makes every client unknown again. That only removes the exception; the guessing bound is unchanged.

Correct credentials from a known client during an identity-wide cooldown are verified normally. Failures from a known client still count toward its own pair budget, so a stolen-network position does not give unlimited guesses.

### 3. In-flight permits

Replace "one attempt in flight per identity" with "one in flight per (identity, client)" plus "at most two in flight per identity". Unknown clients may use only one of the two identity-wide permits, so a known client can always get one.

### 4. Reserved authenticated hashing capacity

Split the existing slots by caller class without adding threads or queues:

- **Authenticated work** (callers that already hold a resolved owner session) may use every slot.
- **Unauthenticated work** may use at most `max-concurrent − reserved-authenticated` slots (proposed default reserved 1 of 4).
- **One unauthenticated slot per client bucket at a time.** A single client cannot occupy the whole unauthenticated budget.

Refusals keep today's responses: 503 for hashing capacity, 429 with `Retry-After` for sign-in admission, with no change to response bodies.

### Proposed configuration

| Property (environment variable) | Proposed default | Bounds |
| --- | --- | --- |
| `keynest.login-throttle.identity-failure-limit` (`KEYNEST_LOGIN_THROTTLE_IDENTITY_FAILURE_LIMIT`) | 20 | ≥ `failure-limit`, ≤ 1000 |
| `keynest.login-throttle.known-client-ttl-seconds` (`KEYNEST_LOGIN_THROTTLE_KNOWN_CLIENT_TTL_SECONDS`) | 2592000 (30 days) | 0 (disabled) to 7776000 |
| `keynest.login-throttle.max-known-clients` (`KEYNEST_LOGIN_THROTTLE_MAX_KNOWN_CLIENTS`) | 10000 | 1–100000 |
| `keynest.password-hashing.reserved-authenticated` (`KEYNEST_PASSWORD_HASHING_RESERVED_AUTHENTICATED`) | 1 | 0 to `max-concurrent − 1` |

Existing properties keep their names, meaning and defaults. Invalid combinations fail startup.

## What this does not do

- It does not add a device token, cookie or any new credential. A known client is a network bucket, not a device. Several owners behind one NAT share it, which is weaker than a device proof and is recorded as residual risk.
- It does not make limits shared across replicas. Shared state remains M2 work (review E3).
- It does not stop a distributed attacker from saturating the *unauthenticated* hashing budget. That still needs ingress limits and deadlines, as [availability controls](../../security/controls/availability.md) already state.
- It does not change account enumeration behavior, registration, the dummy-hash path for unknown accounts or any response body.

## Evidence required for the implementation PR

- Deterministic monotonic-clock tests: pair threshold and cooldown, identity ceiling, known-client exception and its expiry, marker table bounds and pruning, IPv6 /64 bucketing, in-flight permit limits for known and unknown clients, idempotent permit completion.
- Hashing tests: reserved slot available to authenticated work while unauthenticated work is saturated; per-client unauthenticated cap; release on failure.
- HTTP tests through the existing trusted loopback test proxy: a second network can still sign in while the first is in cooldown; a known client signs in during an identity-wide cooldown; an unknown client is refused.
- Updated [login throttling](../../security/controls/login-throttling.md), [availability](../../security/controls/availability.md), threat model T01/T09, operator configuration docs and CHANGELOG.

## Rollback

Reverting the implementation restores identity-only keys and the single shared budget. No data, schema, key or session format is involved; new properties become unused.

## References

- [Source, product and market review](../2026-12-02-source-product-market-review.md), findings E2 and E7
- [OWASP authentication throttling](https://cheatsheetseries.owasp.org/cheatsheets/Authentication_Cheat_Sheet.html#login-throttling)
- [NIST SP 800-63B-4, rate limiting](https://pages.nist.gov/800-63-4/sp800-63b.html)
