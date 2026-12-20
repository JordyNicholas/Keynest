# Rolling back the browser companion build

This is the rollback plan for [ADR-0032](../architecture/decisions/ADR-0032-browser-companion.md) (roadmap C7): an owner's own password rules for one Vault item, the Manager Web form that confirms them, and the browser extension that reads them from a page. Read it before upgrading, and keep it next to [database migrations and recovery](database-migrations.md), whose general rules still apply.

## Before you upgrade

1. Take the usual database backup, and with the keyring on a [keyring backup](keyring.md#keyring-backups), as for any upgrade.
2. Note the image digest (or commit) of the release you run now, so you can go back to exactly it.
3. Nothing else is needed: the upgrade adds one nullable column, `vault_items.item_rules` (Flyway V27), and changes no existing row.

## Going back one release, keeping the database (recommended)

Run the previous release against the same database. Do not restore the database backup just to undo the upgrade: that loses every change made since.

- **It starts.** The previous release does not know V27: Flyway ignores an applied migration it does not have, as it does by default, and the extra nullable column does not trouble its schema check. A test (`PreviousReleaseSchemaTest`) checks the Flyway part on H2 for the newest migration of each release.
- **Every item opens.** An item saved under its own rules keeps its policy ID, which its envelope is sealed with, so the previous release reads it as before.
- **Their rules stop applying.** The previous release checks those items against the rules their address finds (the account's, or a listed site's), so the health report may list them, and a new password for one of them must meet those rules. Saving a new password there moves the item off its own rules for good.
- **Going forward again** needs no step. Items not changed in between are under their own rules again; items that got a new password are on the rules their address finds, and the owner confirms their rules again if wanted. Their old rules string stays in the database but no longer counts, because it no longer matches the policy ID.

The Manager Web and the extension hold no server state. Deploy the previous Web build with the previous API. Owners can remove the extension from the browser's extensions page, or leave it: without a Manager Web that answers it, it hands nothing over.

## Backups across the rollback

A native backup that holds an item's own rules has an `itemRules` field the previous release does not know, so that release's restore refuses the whole file.

- **Before rolling back**, or whenever a backup may be restored by the previous release, each owner exports with **Leave out items' own rules**: `"withoutItemRules": true` in the [export API](../api/vault-export.md) now, and a choice in Manager Web's export dialog from build step 2. An export needs the owner's account password, so the operator cannot make it for them. The file then holds only fields the previous release knows. Each password is kept with its policy ID; the review step says how many items lose their rules.
- **After rolling back**, an export taken on the previous release never holds `itemRules`, so it restores on both releases.
- **Restored on the previous release**, those items open and follow the rules their address finds, as above.
- **Restored on this release or a later one**, they come back with their rules marked unavailable and are checked against the rules their address finds; confirm their rules again with the next password change.
- A backup taken with the rules included stays readable by this release and later ones. Keep one of each if you are unsure which release will restore it.

## Rolling back further

Going back past Vault item kinds (ADR-0031, V26) has its own rules: the CHANGELOG's downgrade note for that step applies on top of this page.

## Rehearsal

On a test installation with synthetic data: save an item under its own rules, export one backup with and one without them, run the previous release on the same database, open the item and restore the backup without rules into a second account, then go forward again and check that the item is under its own rules and the restored copy reads as unavailable.
