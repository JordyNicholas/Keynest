# Vault health report API

Added by [ADR-0028](../architecture/decisions/ADR-0028-vault-health-report.md) (roadmap C2, owner decision D24). It tells an owner which saved passwords fail the account's password rules in force now, which are saved on more than one item, and which are expired or expire soon. Manager Web calls it from the Overview's **Password health** card.

## Request

`POST /api/v1/vault/health`, authenticated with a bearer session or, when [browser sessions](../operators/browser-sessions.md) are enabled, a CSRF-checked browser session. There is no request body and no account password: the answer holds no secret, and a signed-in session can already reveal each password one at a time.

## Behavior

The API reads the owner's items in one read-only transaction and opens each password in memory through the normal read path: the data key, the Seal and item AAD checks, the Seal and AAD floors and the rollback anchor check all apply. For each password it:

- validates it, with the item's username, against the policy that applies to its URL now: a listed site's own rules when the account has site rules on ([site rules](vault-site-rules.md)), otherwise the account's effective policy;
- passes it through HMAC-SHA-256 under a 32-byte key drawn for this request only, to find items with the same password;
- zeroes the plaintext buffer.

The key and the tags are dropped before the answer is built. **Nothing is stored**: no table, column, cache or log line holds a result, and every answer carries `Cache-Control: no-store`. A later request runs the check again.

## Response

`200` with:

| Field | Meaning |
|---|---|
| `asOf` | The time the check used for the expiry and age findings. |
| `policyId` | The account's effective policy. Items whose site rules apply are checked against those instead; see `checkedAgainstPolicyId`. |
| `checkedCount` | Items opened and checked. |
| `attentionCount` | Distinct items with at least one finding that needs attention: fails the rules, reused, expired or expires soon. Age does not count. |
| `failsCurrentRules` | `{id, label, savedUnderPolicyId, checkedAgainstPolicyId, violations, changePasswordUrl}` for each item whose password fails the current rules. `violations` are the validator's codes, for example `password.too_short`. `savedUnderPolicyId` is the policy in force when the item was saved, shown beside the verdict; a different policy ID alone does not mean the password fails. `checkedAgainstPolicyId` is the policy the password was checked against: `policyId`, or `keynest.site.<domain>.<dataset>` when the site's rules apply. |
| `reused` | Groups of two or more items with the same password: `{items: [{id, label, changePasswordUrl}, ...]}`. Only the owner's own items are compared. |
| `expired` | `{id, label, at, changePasswordUrl}` for items whose `expiresAt` is at or before `asOf`. |
| `expiresSoon` | `{id, label, at, changePasswordUrl}` for items that expire within 14 days after `asOf` (the Overview's buckets). |
| `notChangedInOverAYear` | `{id, label, at, changePasswordUrl}` for items whose password was last set more than 365 days before `asOf` (`lastRotatedAt`, or `createdAt` where it is empty). Information only: it is not counted as needing attention, because current guidance (NIST SP 800-63B-4) advises against forced periodic changes. |
| `unchecked` | `{id, label, reason}` for items the read path refused. `VAULT_ITEM_UNAVAILABLE`: the item differs from its owner's rollback anchor, or its anchored row is gone; its label is withheld, as in the Vault list. `VAULT_ITEM_UNREADABLE`: the read path refused to open it (below a Seal or AAD floor, a key it cannot use, or an envelope that fails). An unchecked item has no other finding. |

Every item entry, in each list except `unchecked`, also carries `changePasswordUrl`: the site's change-password page from the [site list](vault-site-rules.md), `https://<host>/.well-known/change-password`, or `null` when the item has no usable `https` address. Keynest never fetches it.

The answer carries item IDs, labels, policy IDs, violation codes, metadata dates and change-password links only: never a password, a tag, a length or a character count. The change-password link is built from the item's own URL and the bundled list. Items appear in the Vault's order, most recently updated first.

## Limits

- The route is on the client and route [rate limit](../operators/runtime.md) shared by every instance.
- Each API instance runs one check at a time per owner and two in total. A request over either is refused at once with `429`, `Retry-After: 5` and `{"code":"VAULT_HEALTH_BUSY"}`; nothing is queued.
- It records a fixed `VAULT_HEALTH_CHECK` [security event](../security/events.md) with the outcome only: no item ID, label or count.

## Error codes

| HTTP | Code | Meaning |
|---:|---|---|
| 401 | (authentication) | Missing, invalid, expired or revoked session. |
| 403 | (CSRF) | A browser session without the matching CSRF header or Origin. |
| 429 | `VAULT_HEALTH_BUSY` | A check for this owner is already running on this instance, or the instance has no free slot; see `Retry-After`. |
| 429 | (rate limiter) | Too many requests from this client; see `Retry-After`. |
| 503 | `VAULT_ANCHOR_UNAVAILABLE` | The rollback anchor could not check the read. No report is given. |

## Item kinds

Since [ADR-0031](../architecture/decisions/ADR-0031-credential-kinds.md), each item is checked against its kind's own rules, reuse is looked for only among logins, backup passphrases and API tokens, and only logins get a change-password link. Two lists are added: `fewRecoveryCodesLeft` (recovery codes with two or fewer left, from the stored count; counted as needing attention) and `tokensWithoutExpiry` (API tokens with no expiry date; information only). An item whose kind and policy ID disagree is unchecked with `VAULT_ITEM_KIND_MISMATCH`. See [Vault item kinds](vault-credential-kinds.md).
