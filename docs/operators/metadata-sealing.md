# Sealed item details (metadata sealing)

Each Vault item's label, URL, username, own password rules and full policy ID are sealed in the database, under the same key as the item's password, and bound to the owner, the item and the item's generation. A stolen database or database backup no longer names the owner's banks, services, sign-in names or sites, and a database writer can't edit, swap or move those details without the item failing to open. This page is the operator side of [ADR-0035](../architecture/decisions/ADR-0035-metadata-sealing.md). Owners see no change.

## What is sealed and what stays plain

| In `vault_items` | Stored as |
| --- | --- |
| Label, URL, username, the item's own rules (`item_rules`), the full policy ID | Sealed together in `metadata_envelope` (Seal v2). The `label`, `url`, `username` and `item_rules` columns are `NULL`. |
| `policy_id` | Only the policy family: `keynest.site`, `keynest.account`, `keynest.page` or `keynest.other`. Built-in IDs (`keynest.default.v1`, `keynest.length-blocklist.v1`) and kind IDs (`keynest.kind.*`) are unchanged. |
| The password or the kind's secret (`envelope_bytes`) | Sealed as before, on item AAD v3, which binds the family and a digest of the full policy ID. |
| Kind, recovery-code count, the For link between items, created, updated and expiry dates, reminder days | Plain, as T07's accepted residual (D34). |

So a reader of the database can still see how many items each owner has, of which kinds, which items are linked, and when each was made, changed and expires.

Search, sort, the duplicate check, the health report and the restore comparison now open each owner's items in memory on the API. Measured on PostgreSQL 16 with 10,000 items for one owner: about 110 ms for a list page and 70 ms for a search. Vaults much larger than that get slower lists.

## Settings

| Setting | Default | Effect |
| --- | --- | --- |
| `KEYNEST_VAULT_METADATA` (`keynest.vault.metadata`) | `sealed` | `sealed` seals details on every write and seals existing items in the background. `plain` is only the way back to an earlier release (see [Going back](#going-back-to-an-earlier-release)): it writes every item's details back to the plain columns. |

Both Compose files pass it. There is nothing to turn on: an upgraded installation starts sealing at its first start.

**With the keyring on** (the default), details are sealed under the owner's data key, like the password. Items still on the environment key wait for the keyring migration to move them first, and are then sealed.

**With the keyring off** (`KEYNEST_KEYRING_ENABLED=false`, such as the [test deployment](test-deployment.md)), details are sealed under the environment vault key (`KEYNEST_VAULT_KEY_HEX`), whichever Seal format `KEYNEST_VAULT_SEAL_FORMAT` sets for passwords. The details envelope itself is always Seal v2. Losing that key loses the details as well as the passwords, as before.

## Upgrading

1. **Stop every older API process before the upgrade.** Migration V30 adds `metadata_envelope` and lets `label` be `NULL`. An older release editing a sealed item writes its details back into the plain columns next to the envelope, and this release then refuses that item (`409 VAULT_ITEM_METADATA_UNREADABLE`). Running more than one API version on one database is not supported.
2. **Back up the database and, with the keyring on, the state directory** ([backups](keyring.md#the-state-directory)).
3. **Start the new release.** New and edited items are sealed at once. A background job seals the rest in small batches every few seconds and logs:
   - `Metadata sealing pass: N items sealed, F could not be sealed yet, R still have plain metadata` while it works. With the keyring on, items still on the environment key wait for the keyring migration and are counted in `R` until it moves them.
   - `Metadata sealing complete: N items sealed in the last pass, none left with plain metadata.` when it has sealed the last ones. An installation with nothing to seal, such as a new one, logs no such line.
4. **The metadata floor.** With the keyring on and new items on data keys, once no row has plain details, the API records the floor in `vault-metadata-floor` in the state directory and logs `Every stored vault item's metadata is sealed, so Manager raised the metadata floor`. From then on a row with plain details, such as one a database writer added, is refused on read with `409 VAULT_ITEM_METADATA_UNREADABLE`. With the keyring off there is no floor: a row with plain details is still read, and the job seals it. A sealed row is refused everywhere if its details are edited, moved, put back from an older generation, or have plain values beside them.

Every rename or other edit is now a new item generation, so the [rollback anchor](keyring.md) and the browser's rollback check see it.

To check progress on PostgreSQL:

```sql
SELECT count(*) FILTER (WHERE metadata_envelope IS NULL) AS plain,
       count(*) FILTER (WHERE metadata_envelope IS NOT NULL) AS sealed
FROM vault_items;
```

## When an item can't be read

`409 VAULT_ITEM_METADATA_UNREADABLE` on an item, and an item shown without its name in the list and the health report, means its details failed to open: the envelope was changed, moved from another item, put back from an older generation, or the row has plain details after the floor. The password is not revealed either. Nothing is repaired automatically. Restore the database from a backup taken before the change, or delete the item and have the owner add it again. The job does not retry such rows.

## Restoring an older database

A database backup from before this release has plain details. With the keyring on and the floor raised, such rows are refused on read with `409 VAULT_ITEM_METADATA_UNREADABLE`, not at startup. Restore it as the [keyring page](keyring.md#restoring-a-database-backup) describes for the rollback anchor and the [Seal format page](seal-format.md#restoring-a-database-backup-with-a-raised-floor) describes for the other floors: start with `KEYNEST_VAULT_AUTOMATIC_FLOORS=false`, which ignores the recorded floors, let the job seal the restored rows, then remove the setting. A `vault-metadata-floor` file that was edited or damaged stops the start; restore it from the state directory backup.

## Going back to an earlier release

An earlier release can't read sealed details. To go back:

1. Start this release with `KEYNEST_VAULT_METADATA=plain`. It removes the metadata floor (even with `KEYNEST_VAULT_AUTOMATIC_FLOORS=false`) and writes every item's details back to the plain columns, logging `Writing metadata back plain: ...` while it works.
2. Wait for `Metadata written back plain: ... the previous release may start now`. Until then, don't start the earlier release.
3. Stop this release and start the earlier one.

Writing back also rewrites each password from item AAD v3, which earlier releases can't open, to item AAD v2 with the full policy ID (item AAD v1 with the keyring off and the Seal v1 writer). If you start this release again later in the default mode, it seals the details again.

## Limits

- Kinds, recovery-code counts, links between items and all dates stay plain (D34).
- Lists and searches cost one decryption per item per request on the API.
- The details are sealed on the server: anyone who runs the API with its keys can read them, as with passwords. Hiding them from the server too is the subject of the zero-knowledge study.
