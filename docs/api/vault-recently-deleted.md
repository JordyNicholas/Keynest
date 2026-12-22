# Recently deleted API

Added by [ADR-0036](../architecture/decisions/ADR-0036-recently-deleted.md). `DELETE /api/v1/vault/items/{id}` and [batch delete](vault-batch-delete.md) move items to Recently deleted. These routes list them, recover one, or delete them for good. All are owner-scoped, take a bearer session or a CSRF-checked [browser session](../operators/browser-sessions.md), and answer with `Cache-Control: no-store`.

An item in Recently deleted answers `404` on every `/api/v1/vault/items/{id}` route, as a deleted item always did, and is left out of the Vault list, search, counts, the health report, export and expiry reminders. It stays there for the installation's retention period (`retentionDays`, 30 by default, see [the operator page](../operators/recently-deleted.md)), then a background job deletes it for good.

## List

`GET /api/v1/vault/recently-deleted`

```json
{"asOf":"2026-12-22T12:00:00Z","retentionDays":30,"items":[
  {"id":"<uuid>","label":"Bank","kind":"login","deletedAt":"2026-12-20T12:00:00Z","purgeAt":"2027-01-19T12:00:00Z","unavailable":false,"unavailableReason":null}]}
```

`purgeAt` is `deletedAt` plus the current retention period; the job deletes the item at its first run after that time. An item whose row doesn't match the owner's rollback anchor comes back with `unavailable: true`, `unavailableReason: "rollback_anchor"` and no label or kind; one whose sealed details can't be opened has `"metadata_unreadable"` and no label. Both can still be deleted for good. The request records the `VAULT_RECENTLY_DELETED_LIST` [security event](../security/events.md).

## Recover

`POST /api/v1/vault/recently-deleted/{id}/recover`, with no body. Needs no password, because nothing is lost. The item returns to the Vault as it was deleted, with its password, details, For links and the same generation. The answer is `200` with the item view, as `GET /api/v1/vault/items/{id}` gives it. It records `VAULT_RECOVER`.

| HTTP | Code | Meaning |
|---:|---|---|
| 404 | (none) | No item with this ID is in this owner's Recently deleted. |
| 409 | `VAULT_ITEM_DUPLICATE` | The Vault already holds an equal item, as on create. Nothing changed. |
| 409 | `VAULT_ITEM_KIND_MISMATCH` | The row's kind and policy ID disagree, which only a database writer could cause. |
| 409 | `VAULT_ITEM_UNAVAILABLE` / `VAULT_ITEM_METADATA_UNREADABLE` | The row doesn't match the rollback anchor, or its details can't be opened. |
| 503 | `VAULT_ANCHOR_UNAVAILABLE` / `INSTANCE_CLAIM_LOST` / `VAULT_WRITE_UNCERTAIN` | Retry later; read the list again first after `VAULT_WRITE_UNCERTAIN`. |

## Delete for good

`POST /api/v1/vault/recently-deleted/delete-permanently`, with the same body, limits, checks and error codes as [batch delete](vault-batch-delete.md):

```json
{"itemIds":["<uuid>"],"confirmCount":1,"accountPassword":"<current account password>"}
```

Every ID must be an item in this owner's Recently deleted, or nothing is deleted (`404 DELETE_SELECTION_UNAVAILABLE`). There is no flag for "everything": a client that empties Recently deleted sends the listed IDs, up to 500 per request, and repeats. On success the answer is `200` with `{"deletedCount": N}`. The rows are removed, the rollback anchor records each deletion, and a For link to a deleted login is cleared. It shares batch delete's rate limit and records `VAULT_DELETE_PERMANENTLY`. This can't be undone.
