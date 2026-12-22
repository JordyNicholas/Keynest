# Recently deleted

When an owner deletes a Vault item, alone or in a batch, Keynest moves it to **Recently deleted** instead of removing it. It stays there for 30 days by default. During that time the owner can recover it without a password, or delete it for good with the account password. After that, a background job deletes it for good. This page is the operator side of [ADR-0036](../architecture/decisions/ADR-0036-recently-deleted.md). The owner side is in the [Vault guide](../manager/vault.md#recently-deleted).

## Settings

| Setting | Default | Effect |
| --- | --- | --- |
| `KEYNEST_VAULT_RECENTLY_DELETED_DAYS` (`keynest.vault.recently-deleted.days`) | `30` | How many days an item stays in Recently deleted, from 1 to 90. The API refuses to start with a value outside that range. The API reads it at startup, so a change takes effect when the API restarts: lowering it then deletes the items past the new period at the next purge run, and the owner's list shows the new dates. |
| `keynest.vault.recently-deleted.purge-interval-millis` | `3600000` (one hour) | How often the purge job runs. At least 1000. |

Both Compose files in `deploy/` pass `KEYNEST_VAULT_RECENTLY_DELETED_DAYS`. There is no setting to turn Recently deleted off: an owner who wants an item gone at once deletes it for good from Recently deleted.

## What an item in Recently deleted still is

- **In the database:** an ordinary row in `vault_items` with `deleted_at` set. Its password and details stay sealed as before. A database backup taken during the retention period holds it until the backup itself is gone. An owner who deleted an item because its password leaked should change that password at the site and delete the item for good.
- **For the keyring and migrations:** an ordinary row. The keyring migration, data key reseal, the Seal and metadata migrations and the vault floors treat it like any other, and a data key it uses is not retired, so recovering it still works.
- **For the rollback anchor:** the anchor's digest covers `deleted_at`, so a database writer who clears it to bring an item back, or sets it to hide one, is caught like any other edit, and the item shows as unavailable.
- **Everywhere else:** absent. The Vault list, search, counts, reads, reveals, updates, the health report, export, the import comparison and expiry reminders all skip it. Moving an item drops its pending reminders; reminders already sent stay recorded, so recovering the item doesn't send them again.

## The purge job

Every interval, one API instance takes the `vault-recently-deleted-purge` job lease and deletes items whose `deleted_at` is older than the retention period. It visits every owner with such items (reading owners 100 at a time) and deletes each owner's items in transactions of up to 100; an item that fails is tried again alone. The first run comes one interval after startup, and a run is skipped while a keyring job, such as a scheduled master key rotation, is running. It deletes through the same path as **Delete for good**, so the rollback anchor records each deletion and a For link to a deleted login is cleared. It logs counts only:

- `Recently deleted purge: N items deleted for good, M could not be deleted yet.` when it deleted or skipped anything. Items that could not be deleted are tried again on the next run.
- `Recently deleted purge unavailable; a later run will retry.` when the run failed, for example because the database was unreachable.

To see how many items wait in Recently deleted, and the oldest:

```sql
SELECT COUNT(*) AS waiting, MIN(deleted_at) AS oldest FROM vault_items WHERE deleted_at IS NOT NULL;
```

## Going back to an earlier release

Releases before ADR-0036 don't know `deleted_at`. With the rollback anchor on (the default with the keyring on), they show every item in Recently deleted as unavailable. With it off, those items come back as ordinary items and are never deleted. So before going back:

1. Ask owners to empty Recently deleted, by recovering or deleting for good each item they want to keep or lose. Or set `KEYNEST_VAULT_RECENTLY_DELETED_DAYS` to `1`, restart the API, and wait a day plus one purge run.
2. Run the query above and wait until `waiting` is `0`. A recovered item is recorded in the anchor again without `deleted_at`, so once no row has it, every anchor record matches what the earlier release computes.
3. Stop the API and start the earlier release. Migration V31 added only the nullable `deleted_at` column and its index, which earlier releases ignore.

Going back past [sealed item details](metadata-sealing.md#going-back-to-an-earlier-release) as well also needs its plain-again run first. The two steps can be done in either order.
