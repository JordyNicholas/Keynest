# Vault batch delete API

Added for [#468](https://github.com/JordyNicholas/Keynest/issues/468). Manager Web uses it for **Delete selected** in the Vault selection bar. Since [ADR-0036](../architecture/decisions/ADR-0036-recently-deleted.md) it moves the items to [Recently deleted](vault-recently-deleted.md) instead of removing them.

## Request

`POST /api/v1/vault/items/batch-delete`, authenticated with a bearer session or, when [browser sessions](../operators/browser-sessions.md) are enabled, a CSRF-checked browser session. The body is JSON:

```json
{"itemIds":["<uuid>","<uuid>"],"confirmCount":2,"accountPassword":"<current account password>"}
```

| Field | Meaning |
|---|---|
| `itemIds` | 1 to 500 distinct canonical UUIDs of the owner's items. They are item identities, independent of UI pagination, search or filters. |
| `confirmCount` | The number of items the owner confirmed. It must equal the number of `itemIds`, so a stale or altered list is refused. |
| `accountPassword` | Immediate verification of the current account password. It does not create a reusable elevated session. |

All three fields are required and no other field is accepted. The body is strictly bounded JSON (64 KiB). Duplicate fields or IDs, malformed UUIDs, trailing documents, a query string or a non-JSON content type fail closed. Do not put the password into a URL, history, storage, logs, analytics or AI context.

## Behavior

The request is all or nothing:

1. The account password is checked first, outside any database transaction.
2. One transaction locks the owner's account row and re-checks that the same session and the verified credential are still current.
3. It reads the requested items by ID and owner. If any ID is missing, already in Recently deleted or belongs to another account, nothing is moved and the answer does not say which ID failed.
4. It moves the items to Recently deleted, drops their pending expiry reminders, and checks the session and credential again before commit. A refusal at that point rolls the whole batch back.

On success the response is `200` with `{"deletedCount": N}`, where `N` equals the number of IDs. Every answer, including size, rate-limit and authentication refusals, carries `Cache-Control: no-store`. Item IDs, labels and passwords are never echoed. The route is rate-limited like the other password-checking routes and records a fixed `VAULT_BATCH_DELETE` [security event](../security/events.md) without the count or any ID.

The owner can recover the items from Recently deleted for the installation's retention period (30 days by default), or delete them for good there with the account password. `deletedCount` counts the items moved.

## Stable error codes

| HTTP | Code | Meaning |
|---:|---|---|
| 400 | `DELETE_INVALID_REQUEST` | Invalid, missing, duplicate or unknown fields, a count mismatch, or a malformed body. |
| 401 | `DELETE_SESSION_REQUIRED` | Missing, invalid, expired, changed or revoked session. |
| 403 | `DELETE_REAUTH_FAILED` | The account password check failed. For a bearer session it is also returned when the password changed during the request; a browser session gets 401 instead. |
| 404 | `DELETE_SELECTION_UNAVAILABLE` | One or more IDs are not this owner's items. Nothing was moved. |
| 413 | `DELETE_REQUEST_TOO_LARGE` / `DELETE_LIMIT_EXCEEDED` | The body is over 64 KiB, or more than 500 IDs were sent. |
| 429 | (rate limiter) | Too many requests from this client; see `Retry-After`. |
| 429 | `RATE_LIMITED` | Too many wrong passwords in this browser session ([limits](../security/controls/login-throttling.md#passwords-given-again-in-a-browser-session)). Wait for `Retry-After` seconds. |
| 503 | `DELETE_FAILED` | Retry later. Nothing was moved. |

Single-item delete (`DELETE /api/v1/vault/items/{id}`) also moves the item to Recently deleted and does not ask for the account password.
