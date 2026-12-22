# ADR 0036 — Recently deleted Vault items

## Status

**Accepted and built** — December 22, 2026 (America/Sao_Paulo), #586, built in #587 (API), #588 (Manager Web) and the guides with the [operator page](../../operators/recently-deleted.md), owner decision D35 ([roadmap §7](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions)). Proposed the same day. The third of the four "next ADR" items that ADR-0033 §5 listed and the owner accepted with it (D30): passkeys (ADR-0034, built), metadata sealing (ADR-0035, built), recently deleted and the zero-knowledge study, proposed one at a time. It answers threat-model row **T23**, where ADR-0033 recorded the residual "Deletion is permanent; a single delete needs no password" and the plan "'Recently deleted' for 30 days with restore, then purged". This is a new feature: each build step that changes code needs the owner's yes before it merges.

**Owner decision, December 22, 2026 (D35).** Asked whether to accept this ADR with the maintainer's four suggestions in §9, the owner answered: "Accept ADR-0036". So:
1. Deleted items stay in Recently deleted for 30 days, with an operator setting from 1 to 90 days and no way to turn it off.
2. Recovering needs no password; deleting permanently and emptying need the account password.
3. Batch delete moves items to Recently deleted too, keeping its password and count confirmation.
4. It is built now in the three steps of §8. Each code step still needs his yes before it merges.

## Context

### What deleting does today

- **One item.** `DELETE /api/v1/vault/items/{id}` removes the row at once. Manager Web asks "Permanently delete this vault item?" and needs no password. The owner lock is held, and links from recovery-code or authenticator items to a deleted login are cleared through the entity, so the rollback anchor records it (ADR-0031 §3, ADR-0035 §5).
- **Several items.** Batch delete (#514, T23) removes up to 500 items in one transaction. It needs a `confirmCount` equal to the number of IDs and a fresh account password, and it is rate-limited. Manager Web says "Keynest cannot undo this. Export them first if you may need them again."
- **After the delete.** The row is gone from the database. The expiry reminder outbox rows go with it (foreign key). Only a database backup or an earlier Vault export holds the item.

### Why that is a risk

T23 lists three ways to lose items: an accidental click, a stale selection, and a coerced or hijacked session that deletes on purpose. Batch delete already makes the second and third harder. A single delete, the most common case, has no safety net, and a hijacked session can delete items one by one without a password. Restoring a whole database backup to recover one item rolls back every other change since the backup.

### What comparable managers do

- **1Password** keeps deleted items in Recently Deleted for 30 days. Items can be restored in that time or deleted permanently at any time ([1Password support](https://support.1password.com/archive-delete-items)).
- **Bitwarden** puts deleted items in a Trash folder for 30 days, with Restore and Permanently Delete ([Bitwarden blog](https://bitwarden.com/blog/bitwarden-talks-trash-and-vault-timeout/)).

Owners moving from either will expect the same.

## Decision

### 1. Deleting moves an item to Recently deleted

A delete, single or batch, sets a new `deleted_at` timestamp on the row (Flyway V31) and leaves everything else as it is: the sealed password, the sealed details (ADR-0035), the generation, the For link and the dates. The item is kept for the **retention period**, 30 days by default, and then purged. The owner can recover it or delete it permanently before then.

`deleted_at` is plain, like the other dates (ADR-0035 §2, D34).

### 2. Where a deleted item does not appear

An item in Recently deleted is treated as absent everywhere except the new Recently deleted list:

- the Vault list, search, the overview counts and the For-link choices;
- `GET`, reveal, update and mark-used on `/api/v1/vault/items/{id}`, the kind lookup before the owner lock, and a second delete of the same item, which all answer `404` as for an item that doesn't exist, so older clients behave as they do after a delete today;
- batch delete, where an ID in Recently deleted counts as unavailable, as a missing ID does today;
- the health report;
- expiry reminders: the outbox scan and its insert guard skip the item, the dispatcher skips any reminder already claimed for it, and moving the item to Recently deleted drops its pending reminders but keeps the record of those already sent, so recovering it doesn't send them again;
- the duplicate check on create and update, so a deleted item doesn't stop the owner from adding it again;
- Vault export, which also leaves out a For link to a login in Recently deleted rather than export a link to an item the file doesn't hold, and the comparison of a `.keynest` import, so importing an item that is in Recently deleted adds it as new.

**The rollback anchor still sees these items.** The Vault list, a single item read and the health report check that every item the anchor records is present (ADR-0025). Items in Recently deleted are still passed to that check, so they are never reported as missing, and the Recently deleted list runs the same check on its own rows.

**For links.** An authenticator or recovery-codes item linked to a login in Recently deleted keeps its link, and editing it keeps that link; a new link to a login in Recently deleted is refused. The item view gains `forItemDeleted`, so Manager Web can say that the login is in Recently deleted. Recovering the login brings the link back with it.

### 3. Recently deleted: list, recover and delete permanently

"Restore" already names importing a `.keynest` file (`VAULT_RESTORE_*`), so bringing an item back is called **recover**. New routes under `/api/v1/vault/recently-deleted`, all owner-scoped and under the owner lock:

| Route | Does | Needs |
| --- | --- | --- |
| `GET /` | Lists deleted items: label, kind, the date it was deleted and the date it will be purged, computed from the current retention setting. Details are opened in memory as in the Vault list (ADR-0035 §4). | A signed-in session |
| `POST /{id}/recover` | Clears `deleted_at`. Runs the duplicate check first and answers `409` like a create if an equal item now exists. | A signed-in session |
| `POST /delete-permanently` | Deletes the given items permanently, up to 500 per request (as built, there is no `all` flag; see the build notes). | The account password, fresh, and a `confirmCount` equal to the number of items, as batch delete asks |

Deleting permanently is a POST, like batch delete, so it falls under the same request rate limit and password-attempt budget. Each route gets the same plumbing as batch delete: the route access list, the no-store response headers and fixed-field security events (moved to Recently deleted, recovered, deleted permanently). The owner's Recent activity shows them, and its existing "Deleted an item" label becomes "Moved an item to Recently deleted".

Recovering needs no password because it loses nothing. Deleting permanently needs one because it can't be undone. A coerced or hijacked session can still move items to Recently deleted, but it can't make them unrecoverable without the password, and the owner sees them there.

Batch delete keeps its password and count confirmation, since it acts on many items at once, and now moves the items to Recently deleted. Manager Web's delete dialogs say the item can be recovered for the retention period and name the page.

### 4. Purging

A scheduled job, leased like the other jobs (ADR-0027 §6), checking the installation claim before it writes and running only while the keyring is unlocked, permanently deletes items whose `deleted_at` is older than the retention period, in bounded batches under each owner's lock. It deletes through the entity, so the anchor records each purge, and clears For links to a purged login the same way. It logs counts only.

| Setting | Default | Effect |
| --- | --- | --- |
| `KEYNEST_VAULT_RECENTLY_DELETED_DAYS` | `30` | Retention, 1 to 90 days. Lowering it purges the items past the new period on the next run; the list shows the new purge dates at once. |

There is no setting to turn Recently deleted off. An owner who wants an item gone at once deletes it permanently from Recently deleted.

### 5. Keys, migrations and the rollback anchor

- Items in Recently deleted are ordinary rows for the keyring, the Seal and metadata migrations and floors, data key reseal and the retirement of data keys. They are resealed and migrated like any other row, and a data key they use is not retired, because recovering must be able to open them.
- The rollback anchor's details digest covers `deleted_at` when it is set, at one fixed position for every details version, sealed or plain rows alike. A database writer who clears it to bring an item back, or sets it to hide one, is caught like any other edit. A row with no `deleted_at` keeps the digest it has today.
- Moving an item to Recently deleted and recovering it don't rewrite the envelope, so the generation doesn't change. The anchor, not the generation, records the move.

### 6. Rollback to an earlier release

An earlier release doesn't know `deleted_at`. For a row in Recently deleted it computes the anchor digest without it, so with the anchor on those items show as unavailable in the earlier release; with the anchor off they reappear as ordinary items and are never purged.

So before going back, every item in Recently deleted is recovered or deleted permanently: owners can do it themselves, and the operator page gives a query that shows how many remain. Once no row has `deleted_at`, every anchor record uses the digest earlier releases compute, because recovering an item re-records it without `deleted_at`. Going back past ADR-0035 as well also needs its plain-again run first (ADR-0035 §7); the two steps can run in either order.

### 7. Not in this ADR

- **Deleting accounts.** Keynest has no account deletion yet; it will need its own retention rules.
- **Versions of an item's password.** Recovering brings back the item as it was deleted, not earlier passwords. Password history is a separate catalog item.
- **Recently deleted for other data,** such as passkeys or recovery codes of the account.

### 8. Build order

1. **API** (feature, needs the owner's yes): V31, the hiding and anchor handling in §2, the routes, events and rate limits in §3, the purge job and setting in §4, the anchor digest and keyring handling in §5, tests for each path, including a hijacked-session test that a permanent delete without the password is refused.
2. **Manager Web** (feature, needs the owner's yes): the Recently deleted page with Recover, Delete permanently and Empty, the new dialog wording, the linked-login notice, and the Firefox and Safari checks in CI.
3. **Guides**: the owner guide, the operator page for the setting and the rollback steps in §6, the API reference and the threat model.

**Build notes (December 22, 2026).**
- Step 1 (API): `POST /delete-permanently` takes the item IDs, up to 500 per request, with the account password and `confirmCount`; it has no `all` flag. Manager Web's **Delete all for good** sends the listed IDs, up to 500 at a time, and with more than 500 items the button says it deletes the first 500 and the owner presses it again, so every permanent delete names what it deletes.
- Moving an item to Recently deleted and deleting it permanently share batch delete's controller, request reader, size limit and session re-checks, so both keep the same rate limit and answers.
- Step 2 (Manager Web): the page is **Vault → Recently deleted** (`/vault/recently-deleted`). Recover needs no password; **Delete for good** and **Delete all for good** reuse batch delete's dialog in a permanent mode, which asks for the count and the account password. An item whose login is in Recently deleted says so and links to the page. The Chrome and Firefox browser check and the Safari check each delete an item, recover it, delete it again and delete it for good.
- Step 3 (guides): the [operator page](../../operators/recently-deleted.md) with the setting, the purge job's log lines, the waiting-items query and the way back; the [owner guide](../../manager/vault.md#recently-deleted); the [API reference](../../api/vault-recently-deleted.md); the security events; T23 is Low, accepted.
- The purge job runs hourly by default (`keynest.vault.recently-deleted.purge-interval-millis`), visits every owner with items due (reading owners 100 at a time), deletes each owner's items in transactions of up to 100 and retries a failing item alone, and goes through the same purge as a permanent delete.

### 9. Questions for the owner, with the maintainer's suggestions (answered: all four accepted, D35)

1. **Keep deleted items for 30 days**, with an operator setting from 1 to 90 days and no way to turn it off. Suggestion: yes. It matches 1Password and Bitwarden.
2. **Recover without a password; delete permanently and Empty with the account password**, as batch delete asks today. Suggestion: yes. It keeps everyday deletes as quick as now and makes the step that loses data the one that needs proof.
3. **Batch delete moves items to Recently deleted too**, keeping its password and count confirmation. Suggestion: yes; otherwise the riskiest delete is the one without a safety net.
4. **Build it now in the three steps of §8.** Suggestion: yes.

## Consequences

- An accidental or coerced delete can be undone for 30 days without restoring a database backup.
- A deleted password stays in the database, and in database backups taken during the retention period, until it is purged. An owner who deletes an item because it leaked should also delete it permanently. The guide says so.
- A database reader can see which items are in Recently deleted and when they were deleted (a plain date, like the others).
- Going back to an earlier release needs Recently deleted to be empty first (§6).

## Threat model

- **T23** (accidental, stale or coerced mass deletion): moves from Medium, accepted to Low, accepted once built. Residual: a hijacked session that also knows the password can still delete permanently; a hijacked session without it can still lose data another way, by overwriting a password or marking recovery codes used, which keeps no earlier version; a database writer can delete rows directly (caught by the anchor, not prevented).
- **T07** gains one plain detail per deleted item, the deletion date, alongside the dates it already lists.

## References

- ADR-0033 §5 (T23 plan), ADR-0031 §3 (For links), ADR-0035 (sealed details), ADR-0025 (rollback anchor), ADR-0027 §6 (job leases).
- [1Password: archive and delete items](https://support.1password.com/archive-delete-items); [Bitwarden: trash](https://bitwarden.com/blog/bitwarden-talks-trash-and-vault-timeout/).
