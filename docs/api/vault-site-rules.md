# Vault site rules API

Added by [ADR-0030](../architecture/decisions/ADR-0030-policy-interoperability.md) §3, §4 and §7 (roadmap C3, owner decision D26). Some websites publish the password rules they accept in [Apple's password-manager-resources list](../operators/site-rules.md). When a Vault item's address is on Keynest's pinned copy of that list and the account has site rules on, the item is generated and checked with the site's rules instead of the account rules, so the password works on the site. Manager Web calls this route from the new item form, the rotation form and the Vault item view. [ADR-0032](../architecture/decisions/ADR-0032-browser-companion.md) §4, §5 and §7 (roadmap C7, owner decision D28) add an item's own rules: a rules string the owner confirms for one item whose site is not listed, read from the page by the browser companion or typed (see [an item's own rules](#an-items-own-rules)).

## Request

`POST /api/v1/vault/site-rules` with `{"url": "..."}`, or `{"url": "...", "itemRules": "..."}`, authenticated with a bearer session or, when [browser sessions](../operators/browser-sessions.md) are enabled, a CSRF-checked browser session. The URL is sent in the body, not the query string, so it stays out of access logs and browser history. The body is read with a 16 KB cap before parsing (`413` above it), `url` may be at most 2,048 characters and `itemRules` at most 4,096 (2,048 once surrounding spaces are trimmed); any other field, a missing or non-string `url`, or unreadable JSON is `400`. An `itemRules` string that is not printable ASCII, too long or does not parse is `400` with `{"code": "VAULT_ITEM_RULES", "violations": [code]}`. An empty `url` is allowed and gives the account rules.

## Response

Always `200` with `Cache-Control: no-store`, whether or not the site is listed, because the form needs the account rules and the change-password link either way. (ADR-0030 §7 sketched `GET ?url=` with `404` for an unlisted site; the body keeps the address out of logs, and one answer shape is simpler for the forms.)

| Field | Meaning |
|---|---|
| `host` | The `https` host taken from the URL, in lower case, or `null` for an empty, non-`https` or unusable address (an IP address, a host without a dot, a numeric top label). |
| `site` | `{domain, rules, dataset}` when the host or a parent domain (down to two labels) is in the copy: the listed domain, its rules as the site publishes them, and the date of the copy. Otherwise `null`. |
| `status` | `NOT_LISTED`, `SWITCHED_OFF` (listed, but the account turned site rules off; with `itemRules`, site rules are off, so the item's own rules are off too), `APPLIED`, or `CANNOT_APPLY` (no password can meet the site's rules, or the item's own rules, together with the account rules that still apply, so the account rules are used). With `itemRules` also `ITEM_RULES` (they would apply), `LISTED_SITE_WINS` (the site is listed, so the copy's rules apply instead) or `NO_HTTPS_ADDRESS` (the URL has no usable `https` host, so the account rules apply). |
| `policy` | `{id, rules}`: the policy a new or replacement password for this URL is generated and checked with. With `APPLIED` the ID is `keynest.site.<domain>.<dataset>`; with `ITEM_RULES` it is `keynest.page.<32 hex>`; otherwise it is the account policy. |
| `accountPolicy` | `{id, rules}`: the account's own policy, for comparison. |
| `notKept` | Account rule fields that gave way to the site or to the item's own rules, for example `minLength` when they allow at most 12 characters. Empty unless `APPLIED` or `ITEM_RULES`. |
| `changePasswordUrl` | The change-password page the copy lists for the host itself (or the host without `www.`; never a parent domain's, so a shared parent such as `gov.br` does not send every subdomain to one page), otherwise `https://<host>/.well-known/change-password`, or `null` when there is no usable `https` host. Keynest never fetches, follows or checks it. |

The route reads only the account's settings and the bundled copy; it makes no network call and stores nothing. It is not on the per-route rate limit of the expensive `POST` routes, because it does no password work and no database write.

## Vault saves

Creating an item and replacing its password resolve the policy on the server from the item's URL in the same way (`VaultService`), whatever the browser sends. A `policyId` in the request must match the resolved one, or the save is refused with `409`; a client cannot choose weaker rules than the server finds. Changing only an item's URL keeps its password and stored `policyId`; the next password change uses the rules for the new URL (a change that sends both uses the new URL), and the health report checks the kept password against them. The stored `policy_id` and the item AAD do not depend on the copy, so items keep reading after the copy is updated or site rules are turned off. The [health report](vault-health.md) checks each item against the rules that apply to its URL now and says which.

## An item's own rules

A website-password item whose site is not in the copy can be saved under a Password Rules string the owner confirms ([ADR-0032](../architecture/decisions/ADR-0032-browser-companion.md) §4 and §5), with the same rules language as the copy, for example `minlength: 8; maxlength: 12; required: lower; required: digit; allowed: ascii-printable;`.

- `POST /api/v1/vault/items` and `PUT /api/v1/vault/items/{id}` take an optional `itemRules` string. The rules apply only to an item with an `https` address whose site is not listed, while the account has site rules on; the account's blocked strings and username check still apply, as with a listed site. The item's `policyId` becomes `keynest.page.` followed by the first 32 hexadecimal characters of the SHA-256 of the string (after surrounding spaces are trimmed). The item AAD binds the policy ID, so the stored string is authenticated by every reveal.
- Rules are set, replaced or removed (`""`) only together with a new `password`; a `PUT` that sends the item's rules back unchanged, for example with a label edit, changes nothing. A `PUT` with a new password and no `itemRules` keeps the item's rules while they still apply, and otherwise uses what the address finds. Changing only the address keeps them. With `generate: true`, rules that allow fewer than 8 characters are refused with `item_rules.too_short_to_generate`; such a password can be saved by hand.
- The item's view carries `itemRules`: the string bound to the item, or `null`. It is kept while site rules are off or after the address moves to a listed site, but then the rules that address finds apply (the lookup above shows which). If the stored string no longer matches the policy ID, for example after a database edit, the item still opens, `itemRules` is `null`, `itemRulesUnavailable` is `true`, and the item is checked against the rules its address finds.
- A refused string answers `400` with `{"code": "VAULT_ITEM_RULES", "violations": [code]}`, where the code is a parser code (`rules.*`), `item_rules.listed_site`, `item_rules.switched_off`, `item_rules.needs_https`, `item_rules.not_login`, `item_rules.needs_new_password`, `item_rules.cannot_apply`, `item_rules.too_short_to_generate` or `item_rules.not_ascii`.
- Native backups carry `itemRules` for items whose rules are in force; restore refuses a file where a row's rules and policy ID disagree, where they do not parse, or where another kind carries rules. A `keynest.page.` row without rules, exported while its stored string did not match, is restored without them and reads as unavailable, as it did at the source.

## Correct an item's own rules

`POST /api/v1/vault/item-rules/correct` adds what a website said when it refused a password to an item's own rules ([ADR-0046](../architecture/decisions/ADR-0046-fix-refused-rules.md) §3). Manager Web calls it from **Fix the rules**. It uses no AI and makes no network call, reads only the account's password rules, changes nothing and answers with `no-store`. Saving the corrected rules is an ordinary save with a new password, as above. Authentication is the same as for the lookup, and the route counts toward the [rate limit](../operators/runtime.md#rate-limit-configuration) for each client.

```json
{"itemRules": "minlength: 8; allowed: ascii-printable;",
 "stated": {"maxLength": 18, "digit": "REQUIRED", "symbolsAllowed": "ANY_EXCEPT_LISTED", "symbolsList": "#%"}}
```

`itemRules` is the string the item uses now; leave it out when the item has no rules of its own. Every field of `stated` is optional, and one left out says nothing:

| Field | Value |
| --- | --- |
| `minLength`, `maxLength` | A whole number from 1 to 1,024 |
| `maxConsecutive` | A whole number from 1 to 16 |
| `uppercase`, `lowercase`, `digit`, `symbol` | `REQUIRED`, `ALLOWED` or `NOT_ALLOWED` |
| `letterRequired` | `true` when a letter of either case is needed |
| `digitOrSymbolRequired` | `true` when a number or a symbol is needed, either one |
| `symbolsAllowed` | `ANY`, `ONLY_LISTED` or `ANY_EXCEPT_LISTED`; the last two read `symbolsList` |
| `symbolsList` | At most 200 characters. Anything but ASCII punctuation is dropped |
| `requiredSymbolsList` | The symbols a required one must come from, in the same form |
| `spaces` | `ALLOWED`, `NOT_ALLOWED` or `NOT_MENTIONED` |

A correction only narrows the rules. Where the old rules and the website's can't both be true, the website's win and `gaveWay` says what went. An item without rules of its own starts from the account's character sets, if it has any. The answer:

| Field | Meaning |
| --- | --- |
| `rules` | The corrected Password Rules string, to send as `itemRules` |
| `changed` | `false` when Keynest's rules for this item already cover all of it |
| `gaveWay` | Any of `LENGTH`, `CHARACTERS`, `SYMBOLS`, `NOW_ALLOWED`, `REQUIRED`, or `ALL` when only the website's rules are left |
| `item` | The corrected rules by themselves: `minLength`, `maxLength`, `characterSets` and `maxConsecutive` |
| `before`, `after` | The same four for what applies to the item now and what would apply, account rules included |
| `notKept` | Account rules that give way to the corrected ones, as in the lookup |

The server doesn't know the item's address, so it can't say whether an item's own rules apply there; the lookup above does. A refusal is `400` with `{"code": "VAULT_ITEM_RULES", "violations": [code]}`. The code is a parser code or `item_rules.not_ascii` for `itemRules`, `item_rules.switched_off` when the account has site rules off, `item_rules.nothing_stated` when `stated` says nothing that narrows rules, `item_rules.contradicts` when its fields contradict each other, or `item_rules.cannot_apply` when no password could meet it together with the account's rules. Any other field, a wrong type or unreadable JSON is `400`, and a body over 16 KB is `413`.

## Error codes

For `POST /api/v1/vault/site-rules`:

| HTTP | Meaning |
|---:|---|
| 400 | Body not `{"url": string}` with an optional `itemRules` string, `url` over 2,048 characters, or `itemRules` refused (`VAULT_ITEM_RULES`). |
| 401 | Missing, invalid, expired or revoked session. |
| 403 | A browser session without the matching CSRF header or Origin. |
| 413 | Body over 16 KB. |
