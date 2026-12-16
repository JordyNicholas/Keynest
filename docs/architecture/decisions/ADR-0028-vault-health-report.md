# ADR 0028 — Vault health report

## Status

**Accepted** — December 16, 2026 (America/Sao_Paulo), #533, owner decision D24 ([roadmap §7](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions)). Proposed December 15, 2026. Roadmap Phase 7B item C2, M2 Track C ([roadmap §4A](../../contributing/project/roadmap.md#4a-post-release-operating-model-and-milestones)); review finding P2/P4 ([December 2 review](../../design/2026-12-02-source-product-market-review.md)); ideas IDEA-001 (rules check) and IDEA-007 (policy drift) in the [idea catalog](../../design/ideas/CATALOG.md). Acceptance fixes the design below; it is not evidence of implementation. Implementation is a new feature (M-a) that touches decryption (M-b review), so each build PR needs the owner's yes before it merges (D17).

**Owner decision, December 16, 2026 (D24).** Asked whether to accept this ADR with the maintainer's four suggestions, the owner answered: "Accept ADR-0028". So:
1. Nothing is stored; the check runs on demand.
2. Age is shown as information, not counted as needing attention.
3. Reuse detection is in the first slice, found in memory per request.
4. No account password is asked for before the check.

## Context

Keynest can tell an owner which passwords are expired or expire soon, from metadata alone (the Overview and the Vault filters). It cannot tell them which saved passwords are weak or shared between sites. Every comparable manager shows this, and the December 2 review names it as the first piece of visible value for M2.

What the API knows today:

| Question | What answers it | Needs decryption |
| --- | --- | --- |
| Expired, or expires within 14 days | `expires_at` (existing buckets) | No |
| When the password was last set | `last_rotated_at` (set at creation and on each password change; a restored row keeps its own) | No |
| Which policy was in force when it was saved | `policy_id` | No |
| Does it pass the rules in force **now** | `PasswordValidator` against the account's effective policy (ADR-0011) | Yes |
| Is the same password saved on another item | Comparing passwords | Yes |

Every save already validates the password against the account's effective policy, so an item fails the current rules only when the owner has since tightened the account policy, or the item predates that validation. IDEA-007 warns that showing the saved `policy_id` alone would mislead: a different policy ID is provenance, not proof that the password fails. A useful report therefore has to open the envelopes.

Storing a password-derived value (for example a keyed digest to find reuse without decryption) would put new secret-derived data in the database and its backups, which T07 already counts as exposed. The review flagged that reuse detection "needs a keyed password-derived value, so it needs an ADR".

## Decision

### 1. An on-demand check that stores nothing

- A new route, `POST /api/v1/vault/health`, owner-scoped from the session as every Vault route. It works with bearer and browser sessions (CSRF-protected like other POSTs).
- The API opens each of the owner's items in turn, in memory, through the normal read path (the data key, the Seal and item AAD checks, the rollback anchor check at read and the AAD and Seal floors all apply), as the duplicate check on create already does, runs the checks below, and zeroes each plaintext buffer as soon as its checks are done.
- **Nothing is stored**: no table, no column, no cache, no browser storage. The response is `Cache-Control: no-store`. A later request runs the check again.
- The response carries item IDs, labels and violation codes only: never a password, a digest, a length or a character count.
- An item the read path refuses (an anchor difference, a row below a floor, an envelope that does not open) is listed as `unchecked` with its existing reason code, never guessed at.

### 2. What the report says

| Finding | Rule | Counted as needing attention |
| --- | --- | --- |
| **Fails current rules** | `PasswordValidator.validate(password, effectivePolicy, username)` is not valid; the response lists its violation codes (for example `password.too_short`) and the policy the item was saved under, beside the verdict (IDEA-007) | Yes |
| **Reused** | Two or more of the owner's items have the same password. Reported as groups of item IDs | Yes |
| **Expired** / **expires soon** | The existing Overview buckets, same `asOf` | Yes |
| **Not changed in over a year** | `last_rotated_at` (or `created_at` where it is empty) more than 365 days before `asOf` | No: shown as information (question 2) |

The date findings come from metadata, but only for items the check opened. An item the read path refuses is listed only as unchecked, with no date finding, so its expiry stays visible in the Overview's counts and the Vault filters but not in the report. *(Clarified December 16, 2026, to match the build in #534.)*

- Reuse is found in memory: each password is passed through HMAC-SHA-256 under a 32-byte key drawn from `SecureRandom` for this request only; equal tags are grouped; the key and tags are dropped when the response is built. Reuse is only within one owner's Vault; no other account is compared.
- The report never scores strength with a model or an estimator beyond the policy. A length-and-blocklist preset (IDEA-022) and credential kinds (C4) can add findings later without changing this design.

### 3. Limits

- The route joins `RATE_LIMITED_POSTS`, so the shared database rate limit (ADR-0027) applies per client and route.
- Per instance, one check at a time per owner and two in total, a resource cap in the manner of the export guard's single slot (ADR-0027 §5): a request over either gets `429` with `Retry-After`.
- The check runs inside one read-only transaction over a snapshot of the owner's items, so the totals agree with each other. It has no item limit beyond the owner's Vault; the export path already opens a whole Vault in one request.
- No account password is asked for. The result holds no secret, and a session that could run the check can already reveal each password one at a time.

### 4. Events and the threat model

- A fixed `VAULT_HEALTH_CHECK` security event (ADR-0009, ADR-0027 §7) records the outcome only: no item IDs, labels or counts, so the log and the `security_events` table do not learn which passwords are weak or shared.
- New threat-model row: **health check as an oracle and as load**. A stolen session learns which items share a password and which fail the rules; it could already reveal each password, so the check adds speed, not power. Bulk decryption costs CPU; the rate limit, the one-at-a-time guard and the instance cap bound it. Residual risk: the response itself, while it sits in the owner's browser memory.
- T07 is unchanged, because nothing new is stored.

### 5. Manager Web

- Overview gets a **Password health** card with a **Check my passwords** button; the result opens a list grouped by finding, each row linking to the item's guided rotation.
- The result lives only in the page's memory and is cleared on sign-out, session change and navigation away from the Overview (the page that shows it), like a revealed password. *(Wording corrected December 16, 2026: the accepted text said "the Vault"; the card is on the Overview, so leaving the Overview is what clears it.)*
- With AI disabled or enabled the report is the same: no model is called.

## Consequences

- Owners can see weak and shared passwords without any new stored data, and act on them with the existing rotation.
- Each check opens the whole Vault on the server, which the export path already does; the rate limit and guards bound the cost.
- A finding is as fresh as the last click, never kept. A later slice could add a scheduled reminder that counts only metadata findings.
- Not covered: breach exposure (C9, M3), strength beyond the policy (IDEA-022), credential kinds (C4), reuse across accounts.

## Build order

1. API: the route, the checks, limits, the event, contract tests (bearer and browser session, H2 and PostgreSQL), cross-tenant denial, unchecked items under an anchor difference and below a floor, and a test that no response, log line or event carries a password or tag.
2. Web: the Overview card and the findings list, with component and HTTPS fixture checks.
3. Docs: the API page, the Vault guide, the threat model row, the changelog.

## Questions for the owner (with the maintainer's suggestions)

1. **Store nothing and compute on demand** (suggested), rather than store a keyed password digest so reuse shows without a click. Storing one adds secret-derived data to every database backup.
2. **Age is information, not a warning** (suggested): show "not changed in over a year" without counting it as needing attention, because NIST SP 800-63B-4 advises against forced periodic changes. The alternative is to count it, with a threshold you pick.
3. **Reuse detection in the first slice** (suggested), found in memory per request as above.
4. **No account password before the check** (suggested), because it shows no secret and a signed-in session can already reveal each password. The alternative is to ask for the password, as export does.
