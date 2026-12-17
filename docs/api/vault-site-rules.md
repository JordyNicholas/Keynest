# Vault site rules API

Added by [ADR-0030](../architecture/decisions/ADR-0030-policy-interoperability.md) §3, §4 and §7 (roadmap C3, owner decision D26). Some websites publish the password rules they accept in [Apple's password-manager-resources list](../operators/site-rules.md). When a Vault item's address is on Keynest's pinned copy of that list and the account has site rules on, the item is generated and checked with the site's rules instead of the account rules, so the password works on the site. Manager Web calls this route from the new item form, the rotation form and the Vault item view.

## Request

`POST /api/v1/vault/site-rules` with `{"url": "..."}`, authenticated with a bearer session or, when [browser sessions](../operators/browser-sessions.md) are enabled, a CSRF-checked browser session. The URL is sent in the body, not the query string, so it stays out of access logs and browser history. The body is read with an 8 KB cap before parsing (`413` above it) and `url` may be at most 2,048 characters; any other field, a missing or non-string `url`, or unreadable JSON is `400`. An empty `url` is allowed and gives the account rules.

## Response

Always `200` with `Cache-Control: no-store`, whether or not the site is listed, because the form needs the account rules and the change-password link either way. (ADR-0030 §7 sketched `GET ?url=` with `404` for an unlisted site; the body keeps the address out of logs, and one answer shape is simpler for the forms.)

| Field | Meaning |
|---|---|
| `host` | The `https` host taken from the URL, in lower case, or `null` for an empty, non-`https` or unusable address (an IP address, a host without a dot, a numeric top label). |
| `site` | `{domain, rules, dataset}` when the host or a parent domain (down to two labels) is in the copy: the listed domain, its rules as the site publishes them, and the date of the copy. Otherwise `null`. |
| `status` | `NOT_LISTED`, `SWITCHED_OFF` (listed, but the account turned site rules off), `APPLIED`, or `CANNOT_APPLY` (listed, but no password can meet the site's rules together with the account rules that still apply, so the account rules are used). |
| `policy` | `{id, rules}`: the policy a new or replacement password for this URL is generated and checked with. With `APPLIED` the ID is `keynest.site.<domain>.<dataset>`; otherwise it is the account policy. |
| `accountPolicy` | `{id, rules}`: the account's own policy, for comparison. |
| `notKept` | Account rule fields that gave way to the site, for example `minLength` when the site allows at most 12 characters. Empty unless `APPLIED`. |
| `changePasswordUrl` | The change-password page the copy lists for the host itself (or the host without `www.`; never a parent domain's, so a shared parent such as `gov.br` does not send every subdomain to one page), otherwise `https://<host>/.well-known/change-password`, or `null` when there is no usable `https` host. Keynest never fetches, follows or checks it. |

The route reads only the account's settings and the bundled copy; it makes no network call and stores nothing. It is not on the per-route rate limit of the expensive `POST` routes, because it does no password work and no database write.

## Vault saves

Creating an item and replacing its password resolve the policy on the server from the item's URL in the same way (`VaultService`), whatever the browser sends. A `policyId` in the request must match the resolved one, or the save is refused with `409`; a client cannot choose weaker rules than the server finds. Changing only an item's URL keeps its password and stored `policyId`; the next password change uses the rules for the new URL (a change that sends both uses the new URL), and the health report checks the kept password against them. The stored `policy_id` and the item AAD do not depend on the copy, so items keep reading after the copy is updated or site rules are turned off. The [health report](vault-health.md) checks each item against the rules that apply to its URL now and says which.

## Error codes

| HTTP | Meaning |
|---:|---|
| 400 | Body not `{"url": string}`, or `url` over 2,048 characters. |
| 401 | Missing, invalid, expired or revoked session. |
| 403 | A browser session without the matching CSRF header or Origin. |
| 413 | Body over 8 KB. |
