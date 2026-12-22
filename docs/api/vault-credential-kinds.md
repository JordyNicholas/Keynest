# Vault item kinds

[ADR-0031](../architecture/decisions/ADR-0031-credential-kinds.md) gives every Vault item a **kind**. A website password is `login`, as every item was before. The other kinds are checked against their own built-in rules from the policy library (`keynest.kind.<kind>.v1`), never against the account's or a website's rules.

| `kind` | Holds | Rules | Generated |
| --- | --- | --- | --- |
| `login` (default) | A website or service password | The account's rules or the website's own rules | Yes |
| `backup-passphrase` | A passphrase for a backup, disk or export | 20 to 1,024 characters, spaces allowed, no run of more than 4 identical characters, no control characters, the username check, the account's blocked strings, and never the Keynest account password | Yes: 24 letters and digits |
| `api-token` | A token or key a vendor issued | 8 to 1,024 printable ASCII characters without whitespace | No |
| `authenticator-key` | A website's TOTP seed | A base32 key of 16 to 128 characters after spaces, hyphens and `=` are removed, or an `otpauth://totp/` link of at most 2,048 characters with one valid `secret` | No |
| `recovery-codes` | A website's single-use recovery codes | 1 to 50 lines in at most 4,096 characters, each 4 to 64 printable ASCII characters, no duplicates ignoring case | No |

## Create and update

`POST /vault/items` takes an optional `kind` (default `login`) and, for an authenticator key or recovery codes, an optional `forItem`: the ID of one of the owner's own login items. The secret is sent in `password` for every kind, and the reveal answer keeps the `password` field name.

- An unknown kind, `generate: true` for a kind Keynest does not generate, or a `forItem` on another kind answers `400`. A `forItem` that is not one of the owner's login items answers `404` (another owner's item) or `400` (not a login).
- A `policyId` sent with a non-login kind must be the kind's own, or the request answers `409`.
- Refused secrets answer `400` with `code: VAULT_PASSWORD_POLICY` and fixed violation codes: the `password.*` codes, `secret.not_base32`, `secret.otpauth_invalid`, `secret.no_codes`, `secret.too_many_codes`, `secret.duplicate_code`, `secret.control_character`, `secret.too_long`, and `secret.same_as_account_password` for a backup passphrase equal to the Keynest account password. That comparison uses the stored Argon2id hash under the password-hashing admission, so it can answer `503` when password operations are busy. Only a passphrase that already meets the kind's rules is compared. Each comparison counts against a per-owner window under the shared rate-limit settings; past it the request answers `429 VAULT_PASSWORD_CHECK_LIMITED` with `Retry-After`. Turning rate limits off (`keynest.rate-limit.enabled=false`) removes this limit too. A generated passphrase skips the comparison. No answer echoes the secret.
- `PUT /vault/items/{id}` may send `kind`, which must be the item's own (`400` otherwise): the kind never changes. `forItem` set to an ID links the item, an empty string clears the link, and leaving it out keeps it. Moving the login item to [Recently deleted](vault-recently-deleted.md) keeps the link, shown with `forItemDeleted: true`, and new links to it are refused; deleting the login for good clears every link to it.
- The duplicate check compares only items of the same kind.

Item answers include `kind`, `codesLeft` (recovery codes only) and `forItem`. So do the rows of [browse and search](vault-browsing.md), and search takes an optional `kind` filter.

## Recovery codes: mark one used

`POST /vault/items/{id}/recovery-codes/use` with `{"index": 0, "generation": 7}` removes the code at `index`, counted from 0 in the list as last revealed, and seals the rest as the item's next generation. `generation` must be the one that reveal reported. The answer is the item, with the lower `codesLeft`, and `Cache-Control: no-store`.

| Status | When |
| --- | --- |
| `409 VAULT_ITEM_CHANGED` | The item changed since that reveal; reveal it again |
| `400` | Not a recovery codes item, no code at that position, or the last code (replace the list instead) |
| `404` | Not one of the owner's items |

## A kind that disagrees with its policy

The API always writes the kind and the policy ID together, and the policy ID is part of the item AAD. A row whose kind and policy ID disagree, which only a database writer could make, is listed with `unavailable: true` and `unavailableReason: kind_mismatch` and no details; reveal and update answer `409 VAULT_ITEM_KIND_MISMATCH`; the health report lists it as unchecked with `VAULT_ITEM_KIND_MISMATCH`; and an export fails. Delete still works. Items that differ from the rollback anchor say `unavailableReason: rollback_anchor`.

## Health report, backups and tools

- The [health report](vault-health.md) checks each item against its kind's rules, looks for reuse only among logins, backup passphrases and API tokens, adds `fewRecoveryCodesLeft` (two or fewer, needs attention) and `tokensWithoutExpiry` (information), and gives change-password links for logins only.
- [Backups](vault-portability.md) write `kind`, `forItem` and `codesLeft` only for non-login items, so a backup of logins alone is the same as before. Restore checks each row against its kind, refuses a login row with a `keynest.kind.` policy ID, recounts the codes, keeps a `forItem` only when its login is written by the same restore, and compares a row only with items of its own kind (a target of another kind is reported as changed). Restore does not compare a backup passphrase with the account password, and nothing else detects a restored passphrase equal to it; the health report finds reuse only among Vault items. Releases before this change refuse a backup that holds a non-login item.
- `POST /tools/validate` takes an optional `kind` in its body, and `POST /tools/generate` an optional `kind` query parameter; both use only the kind's built-in rules, so for a backup passphrase they do not apply the account's blocked strings or the account-password comparison that saving the item does.

All of these routes work with bearer and browser sessions, CSRF-checked for writes.
