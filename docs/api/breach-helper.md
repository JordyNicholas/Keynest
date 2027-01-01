# Breach helper: which saved logins a breach affects

The Manager API and Manager Web implement [ADR-0045](../architecture/decisions/ADR-0045-breach-helper.md). There are two parts:

- **Finding the affected items** uses no AI and is always available to a signed-in owner.
- **Reading a breach email** takes private details out of a pasted email and sends the rest to an AI provider with the owner's own key. A [server the operator added](../operators/ai-own-server.md) may need no key, and then the request carries none. It is off unless the operator turns on two switches. Its answer only fills in the search.

In Manager Web both are on **Check a breach** (`/breach`), linked from the **Password health** card. The [Vault guide](../manager/vault.md#check-a-breach) explains it for owners.

## Find the affected items

`POST /api/v1/vault/breach-check`, with a bearer session or a CSRF-checked browser session:

```json
{"sites": ["acme.com"], "companies": ["Acme Travel"], "lastDay": "2026-03-19"}
```

- **`sites`**: at most five host names or addresses. Only the host counts, without `www.`.
- **`companies`**: at most five names. At least one site or company is needed, and each is at most 100 characters.
- **`lastDay`**: the last day someone could have taken the data, from 1990 to today (in UTC, and one day more for places east of it). Leave it out or `null` if nobody knows.

Any other field, type or value answers `400 {"code":"VAULT_BREACH_CHECK_INVALID"}`.

```json
{"searched": {"sites": ["acme.com"], "companies": ["Acme Travel"], "lastDay": "2026-03-19"},
 "affected": [{"id": "…", "label": "Trips", "username": "sam", "kind": "login", "match": "SITE", "status": "CHANGE",
   "addedAt": "2025-02-01T10:00:00Z", "changePasswordUrl": "https://acme.com/.well-known/change-password",
   "sharedWith": [{"id": "…", "label": "Forum"}]}],
 "uncheckedCount": 0, "notComparedCount": 0}
```

| Field | Meaning |
|---|---|
| `match` | `SITE`: the item's address is the site, a part of it, or the site it is a part of. `NAME`: only the name is the same, in the item's label or address, so the owner has to judge. Recovery codes and authenticator keys follow the login they belong to |
| `status` | `CHANGE`: not changed in Keynest since the breach. `CHANGED_SINCE`: changed after it. `ADDED_SINCE`: added after it and not changed since, so Keynest can't tell how old the password is. `NO_DATE`: no date was given |
| `lastChangedAt`, `addedAt` | When its password was last changed in Keynest, if ever, and when it was added |
| `changePasswordUrl` | Keynest's own link for a login, from the [site list](vault-site-rules.md) or the standard address |
| `sharedWith` | Other items with the same password or secret. Left empty for `CHANGED_SINCE`, whose new password wasn't exposed |
| `uncheckedCount` | Items whose details Keynest can't read, so nobody knows whether they match |
| `notComparedCount` | Items whose secret couldn't be opened to look for shared ones |

- **The day counts until it has ended everywhere,** twelve hours after it ends in UTC. A password changed on the last day itself still says `CHANGE`.
- **An empty `affected` never means that the owner is safe.** Keynest has no list of which names and sites belong to one company.
- **Items in Recently deleted** aren't searched.
- **No secret in the answer**, which is `no-store`. Nothing is stored, and the names searched for are never logged.
- **Limits.** It shares the [health report](vault-health.md#limits)'s limit: one check at a time per owner and two per instance, else `429 {"code":"VAULT_HEALTH_BUSY"}` with `Retry-After: 5`. `503 VAULT_ANCHOR_UNAVAILABLE` means that the rollback anchor couldn't check the read.
- **Events.** Each search records `VAULT_BREACH_CHECK` with the outcome only.

## Clean a pasted email

`POST /api/v1/ai/breach/clean` with `{"text": "…"}`, at most 30,000 characters and 96 KiB. **No provider is called.** It answers:

```json
{"text": "Dear [name],\n\nAcme was breached on March 19, 2026. See [link].", "unreadItems": 0, "sendLimit": 12000,
 "removed": {"links": 1, "emails": 0, "usernames": 0, "numbers": 0, "codes": 0, "names": 1}}
```

- **What is taken out** is listed in [ADR-0045 §3](../architecture/decisions/ADR-0045-breach-helper.md#3-what-is-taken-out): links, email addresses, the owner's saved usernames (also those in Recently deleted) and account address, numbers of six digits or more, the last digits of cards, old dates, anything that looks like a code or a password, and the name in a greeting.
- **What can remain:** other names, postal addresses, short or unusual codes, and an email address spelled out in words. So the owner reads the text before it goes.
- **`unreadItems`** counts items whose details Keynest can't open, whose usernames may therefore still be in the text.
- It records no event of its own.

## Read a cleaned email

`POST /api/v1/ai/breach/read` with the key in `X-Keynest-AI-Key`, or `"savedKey": true` for the owner's [saved key](saved-ai-keys.md#using-a-saved-key):

```json
{"providerId": "gemini", "text": "Dear [name],\n\nAcme was breached on March 19, 2026. See [link]."}
```

- **Only a clean text is sent.** The server cleans it again. If that changes anything, nothing goes to the provider, and the answer is `{"sent": false, "found": false, "cleaned": {…}}` with the text cleaned again, in the shape above.
- **What the provider receives:** a fixed instruction and the text inside a delimited data block, with a strict schema of fixed fields. Nothing else: no item, account or Vault data. It can tell from the text that the owner has an account with that company. At most 12,000 characters are sent.
- **What comes back:**

  ```json
  {"sent": true, "found": true, "sites": [], "companies": ["Acme"], "lastDay": "2026-03-19", "precision": "DAY",
   "exposed": {"passwords": "EXPOSED", "paymentDetails": "NOT_SAID", "idNumbers": "NOT_SAID", "contactDetails": "EXPOSED"}}
  ```

  - `sites` and `companies` hold only names that stand in the text that was sent, as the text writes them.
  - `lastDay` is worked out by Keynest, and left out when the year doesn't stand in the text. `precision` is `DAY`, `MONTH` or `YEAR`: with only a month or a year, it is the last day of it, at most today.
  - `exposed` gives `EXPOSED`, `NOT_EXPOSED` or `NOT_SAID` for each kind of data.
- **`{"sent": true, "found": false, "reason": "…"}`** when nothing could be used: `NO_NOTICE` when the provider says that the text isn't about a breach, `NO_COMPANY` when it names no company or site from the text.
- **Errors and limits** are those of the [rules suggestion](policy-help.md#rules-suggestion), whose admission it shares: five AI requests a minute per owner, twenty per instance and two at a time.
- **Events.** Each request records `AI_BREACH_READ` with `FOUND`, `NOT_USABLE` or the error code, and the provider's status and attempts when it was called. Never the text, the answer or the key.

## Configuration

| Setting | Default | Meaning |
| --- | --- | --- |
| `KEYNEST_AI_BREACH_HELPER_ENABLED` (`keynest.ai.breach-helper-enabled`) | `false` | Offer reading a pasted breach email. Needs `KEYNEST_AI_ENABLED=true` and at least one provider too. While it is off, both AI routes answer `503 {"error":"AI_DISABLED"}` |

Providers and models are [shared with the other AI features](policy-explanations.md#configuration-and-limits). `GET` and `PUT /api/v1/account/password-policy` answer `aiBreachHelper: true` when it is offered. The local Compose files don't forward this setting, not even the one for a [model of your own](../operators/ai-own-server.md). Going back a release needs no step, because nothing is stored.

## Whether it helps

Nobody has tested the reading with a real provider, and the page says so. The [success test](../design/ai/breach-helper-success-test.md) has twelve made-up emails. The search doesn't depend on it.
