# ADR 0022 — Explicit session transport provenance

## Status

Accepted with the maintainer-approved #349 / PR #351 runtime diff on November 28, 2026; merged at `ead38bdf4bfa646aafd4a3807ba4f6c9b3ec7b9d`. This narrowly extends ADR-0007 with server-side session provenance; it does not adopt or enable the broader [cookie/CSRF proposal](../../design/browser-transport/ADR_0007_REASSESSMENT.md).

## Context

ADR-0007 retains digest-only opaque bearer sessions. The accepted direction of #331 calls for transport isolation before any future same-origin HTTPS browser-cookie mode. A token's entropy and digest do not identify the transport that is allowed to present it. A later cookie issuer must not accidentally create a credential accepted by the existing bearer paths.

## Decision

- Add V10 `auth_sessions.transport_kind`, non-null `VARCHAR(16)`, default `BEARER`, checked against `BEARER` and reserved `BROWSER_COOKIE`. Existing rows become `BEARER` without changing owner, digest, creation/expiry timestamps or Vault data.
- All current constructors and issuance paths create only `BEARER`. There is no public transport selector, cookie factory, cookie authentication path, Set-Cookie response, CSRF bootstrap or browser storage change in this slice. `BROWSER_COOKIE` is reserved and unusable; tests alone insert/relabel it with direct database access.
- Bearer authentication accepts only `BEARER`. Password replacement, owner-wide revocation and existing-owner verification repeat the transport check in their fresh owner-locked transactions. Single-session logout checks before locking and conditionally deletes only bearer rows after locking.
- Queued existing-owner proofs require the initiating session to remain an active bearer at admission, claim, delivery eligibility, preflight and consumption. Signup proof remains independent of a session. A denied proof attempt does not establish mailbox ownership or consume valid proof.
- Owner-wide revocation, password replacement's removal of old sessions, expiry cleanup and stopped-writer recovery invalidation deliberately cover every namespace. Transport checks constrain the caller's authority, not the scope of administrative invalidation.
- Never convert an existing session between transports. A future cookie issuer needs a separately reviewed fresh-issuance contract and full CSRF/HTTPS lifecycle.
- Keep digest lookup and uniqueness unchanged. Never expose transport selection or stored session entities through the API. Existing public responses, bearer clients, exact-origin non-credentialed CORS, encryption envelopes and keys retain their contracts.

## Deployment and rollback

Stop all writers, retain the database backup and matching vault key, migrate with one compatible instance, verify history/JPA and retained bearer/Vault access, then resume the fleet. The added column and check can lock or rewrite the session table depending on database/version; assess the actual installation size and deployment window. No production migration is performed by this PR.

Prefer a provenance-aware forward fix. Pre-V10 binaries ignore the label and therefore **must not run with any non-BEARER row**: they could accept a reserved credential as a bearer. This slice issues only bearer sessions, but that fact is not a blanket rollback guarantee for a modified database or a later cookie issuer. With all writers stopped, first inventory counts without exporting digests, revoke every incompatible session, and prove no non-BEARER rows remain before considering an otherwise compatible bearer-only binary. Keep V10 columns, constraints and Flyway history; never relabel an incompatible session as bearer. Existing activation/restore restrictions remain authoritative. A future cookie implementation must separately specify cookie expiry, storage clearing, explicit switching, fresh sign-in and rollback tests.

## Verification and limits

The PR records exact-source checks. The shared H2/PostgreSQL V9 upgrade contract checks unchanged owner/digest/timestamps, safe defaults and invalid-label refusal. Existing populated legacy upgrades retain readable Vault data and usable bearer sessions. Shared application tests cover wrong-transport authority, fresh transaction checks, queued/claimed proof refusal, non-consumption, owner-wide invalidation and bearer-only replacement. HTTP tests suppress credential-bearing request/response dumps and compare status or booleans. Expiry cleanup and PostgreSQL stopped-writer restore invalidate reserved rows as well.

This foundation does not mitigate JavaScript readout of existing bearer tokens, implement CSRF or prove cookie/ingress/browser lifecycle behavior. T02, H1, T01, M1 and actual deployment/mailbox acceptance stay open. Maintainer-assisted testing is deferred while unavailable; automated evidence is recorded separately.

## Approval and verification receipt

The maintainer explicitly approved PR #351 in chat. Reviewed head `1cb4fd180ab6cad4ccd47948a25955633d68cc68` and merged main have the identical tree `215ae7569d1128c64e1b43856c8a5533a94e9823`. [Candidate CI 46214470286](https://github.com/JordyNicholas/Keynest/actions/runs/46214470286) passed all seven application checks on attempt 2 after one unchanged-source failed-job-only retry; [dependency run 46214470276](https://github.com/JordyNicholas/Keynest/actions/runs/46214470276) passed on attempt 1. Both JDKs ran 460 Manager cases with zero skips, and all four browser topology/motion journeys passed on the retry. The original action-not-observed timeout remains recorded under #328 and is not a fixed product cause. Manual, mailbox and deployed-ingress acceptance remain deferred; this acceptance covers provenance only.
