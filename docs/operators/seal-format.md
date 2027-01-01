# Seal format rollout (ADR-0024)

The Manager stores each vault password in a Seal envelope. [ADR-0024](../architecture/decisions/ADR-0024-seal-v2-envelope.md) adds Seal v2, which also authenticates the envelope header (key ID, suite, flags). [ADR-0025](../architecture/decisions/ADR-0025-vault-rollback-detection.md) §1 adds item AAD v2, which also binds each envelope to its row's generation. This page covers the operator settings, the rollout order, database-backup restores and the limits that remain.

| Setting (Docker environment variable) | Default | Effect |
| --- | --- | --- |
| `keynest.vault.seal-format` (`KEYNEST_VAULT_SEAL_FORMAT`) | `v1` | Format of new writes: new items, password updates, restored items and migrated rows. |
| `keynest.vault.seal-migration.enabled` (`KEYNEST_VAULT_SEAL_MIGRATION_ENABLED`) | `false` | Runs the migration to v2 in the background. Requires `seal-format=v2`. |
| `keynest.vault.seal-migration.batch-size` (`KEYNEST_VAULT_SEAL_MIGRATION_BATCH_SIZE`) | `100` | Rows per batch, 1 to 1000. |
| `keynest.vault.seal-migration.interval-millis` (`KEYNEST_VAULT_SEAL_MIGRATION_INTERVAL_MILLIS`) | `5000` | Pause between batches, 100 to 3,600,000 ms. |
| `keynest.vault.seal-floor` (`KEYNEST_VAULT_SEAL_FLOOR`) | `v1` | Lowest format any read accepts. `v2` refuses v1 envelopes. Requires `seal-format=v2` and a finished migration. |
| `keynest.vault.aad-floor` (`KEYNEST_VAULT_AAD_FLOOR`) | `v1` | Lowest item AAD version any read accepts. `v2` refuses rows below item AAD v2. Requires `seal-floor=v2` and a finished migration. |
| `keynest.vault.automatic-floors` (`KEYNEST_VAULT_AUTOMATIC_FLOORS`) | `true` | With the keyring on, Manager raises the Seal, item AAD and legacy-key floors itself once no stored row is below them (see [Floors Manager raises itself](#floors-manager-raises-itself)). `false` uses only the settings above and ignores the record, for a deliberate restore of an older database. |

Invalid values or combinations stop startup.

## How it works

- **Reads** accept v1 and v2 until the floor is raised. Then every read path refuses v1: reveal, export, restore comparison and the duplicate check.
- **The floor is configuration, not data.** A database writer cannot lower it. `vault_items.seal_version` only records each row's format for progress and the startup check. Reads always parse the envelope itself, so a row whose v1 envelope is recorded as v2 is still refused under the floor.
- **Item AAD v2.** Every Seal v2 write (new items, password updates, restored items and migrated rows) seals under item AAD v2: the item AAD v1 fields with version byte `0x02`, followed by the row's generation (8 bytes, big-endian). The generation starts at 1 and rises by one with every new envelope, in the same transaction. A reveal therefore proves which generation the envelope was sealed for: an older envelope put back under the current generation, the current envelope under another generation, or an envelope moved to another item does not open. Seal v1 writes stay on item AAD v1, so a build that only reads item AAD v1 can still open them.
- **Item AAD v3 (ADR-0035).** With [sealed item details](metadata-sealing.md), the default from that release on, every write instead uses item AAD v3: item AAD v2's fields with version byte `0x03`, the plain policy family in place of the full policy ID and a SHA-256 of the full ID, which the sealed details hold. This holds for Seal v1 and Seal v2 writes alike. The item AAD floor and every count on this page treat item AAD v3 as current, like v2.
- **The migration** walks the rows that are not yet v2 on item AAD v2, in id order and bounded batches. Each row is handled in its own transaction under the owner's lock, the same lock user edits take:
  - the envelope is opened with the row's recorded AAD (the legacy policy ID, item AAD v1 or item AAD v2);
  - the same plaintext is sealed as v2 under item AAD v2 for the row's next generation;
  - `aad_version` is set to item AAD v2, or v3 with sealed item details. A row on item AAD v2 or v3 is never rewritten below item AAD v2 by this migration (only the [way back](metadata-sealing.md#going-back-to-an-earlier-release) takes a row from v3 to v2, or to v1 with the keyring off and the Seal v1 writer).

  Legacy rows therefore also gain their per-item binding. Labels, expiry and `updated_at` do not change.
- **Progress survives restarts.** A migrated row leaves the pending set, so a restarted or second API instance carries on where the rows left off and never re-encrypts a finished row.
- **Failures** (for example an envelope that does not open with the configured key) roll back that row only. The row stays pending and is retried on the next pass. The log reports counts only:
  - `Seal v2 migration pass: … rows migrated, … rows could not be migrated, … rows pending.` With the keyring moving rows to data keys, the same lines say `Keyring migration` ([keyring](keyring.md#moving-an-upgraded-installation-to-data-keys)).
  - `Seal v2 migration complete: … none pending.` once nothing is left.
- **Startup with `seal-floor=v2`** refuses while any row is not yet recorded as v2 or is still on the legacy AAD, and names how many. Rows on item AAD v1 do not hold up the Seal floor.
- **Startup with `aad-floor=v2`** also refuses while any row is below item AAD v2, and names how many. Both checks are operator safety checks; the read-time refusal is the security control. A row recorded as item AAD v2 is opened with item AAD v2, so rewriting `aad_version` cannot make an older envelope open.
- **What stays on v1.**
  - Portable `.keynest` backups stay on Seal v1 (container profile 1), and restoring one reseals each item under the receiving build's writer.
  - The public tools demo stays on v1.
- **Key ID rule.** With `seal-format=v2`, startup refuses a `keynest.vault.key-id` that is not 1 to 255 UTF-8 bytes without NUL.

## Rollout

1. Every API instance that shares the database must run a build that reads v2 before any instance writes v2; older builds fail on v2 rows. Before enabling the migration or the floor, every instance must also run a V14-aware build (this release or later). Older builds do not maintain `seal_version`.
2. Back up the database. Keep the vault key and key ID separately ([database migrations](database-migrations.md)).
3. Set `KEYNEST_VAULT_SEAL_FORMAT=v2` and `KEYNEST_VAULT_SEAL_MIGRATION_ENABLED=true`, then restart.
4. Wait for `Seal v2 migration complete`. If rows could not be migrated, find them, fix or delete them, and let the next pass retry them. To find them, use `SELECT id FROM vault_items WHERE seal_version IS DISTINCT FROM 2 OR aad_version NOT IN (2, 3) OR aad_version IS NULL`. The usual cause is a wrong vault key.
5. Set `KEYNEST_VAULT_SEAL_FLOOR=v2`, optionally turn the migration off, and restart. Startup confirms that nothing is pending.
6. Set `KEYNEST_VAULT_AAD_FLOOR=v2` and restart. With the keyring, raise it after the Seal floor and before the legacy-key floor ([keyring](keyring.md)). An installation that raised the Seal floor with an earlier release has rows on item AAD v1: turn the migration on again first, and wait for `Seal v2 migration complete`.

## Floors Manager raises itself

With the keyring on, the default, every new or changed item is written as Seal v2 under item AAD v3 (item AAD v2 with `KEYNEST_VAULT_METADATA=plain`) with its owner's data key. So once no stored row is below a floor, nothing Manager writes will be either, and Manager raises that floor itself (ADR-0033 §5, T05):

- **When:** at every start, and when a migration pass reports none pending.
- **Which:** the Seal floor once no row is below Seal v2, then the item AAD floor once no row is below item AAD v2, then the legacy-key floor once no item or second-factor secret uses the legacy key. A new installation gets all three at its first start; an upgraded one gets them when its [migration](keyring.md#moving-an-upgraded-installation-to-data-keys) finishes.
- **From when:** the Seal and item AAD floors apply at once, also while the API runs. The legacy-key floor applies from the next start, which is when `KEYNEST_VAULT_KEY_HEX` stops being read.
- **Where it is kept:** the file `vault-floors` in the [state directory](keyring.md#the-state-directory), mode `0600`. The log says once which floors were raised. Manager never lowers a floor: a floor in force is the higher of your setting and the record. Back the file up with the rest of the state directory. A malformed `vault-floors` file stops startup; the file carries no signature, so anyone who can write the state directory can still change it, as they can change the settings.
- **Writes:** a recorded Seal floor with the keyring back on the legacy key (the migration turned off before any data key was used) needs `KEYNEST_VAULT_SEAL_FORMAT=v2`; with `v1`, startup refuses, as it does for the settings.
- **What it stops:** a row put back below a recorded floor, by a database writer or by restoring an older database, stops startup with its count and a pointer here, as a raised setting does. Every read refuses such a row too.
- **The keyring off:** there is no state directory, so only your settings count, as before. Hosts without a persistent disk (Render in the [test deployment](test-deployment.md)) are in this case.

To restore an older database on purpose, start with `KEYNEST_VAULT_AUTOMATIC_FLOORS=false`, which ignores the record, and follow the restore steps below and in [keyring](keyring.md#restoring-a-database-backup). Once the migration reports `Keyring migration complete`, remove the setting and restart: the record still holds the floors, and the migrated database now meets them. Removing `vault-floors` itself also lowers them, until Manager raises them again.

## Restoring a database backup with a raised floor

A database backup taken before the floor was raised brings back v1 rows. The API then refuses to start with `seal-floor=v2`. This procedure is rehearsed end to end by `VaultSealRolloutRehearsalTest`:

1. Set `KEYNEST_VAULT_AAD_FLOOR=v1` and `KEYNEST_VAULT_SEAL_FLOOR=v1` (keep `KEYNEST_VAULT_SEAL_FORMAT=v2`). With the keyring on, also set `KEYNEST_VAULT_AUTOMATIC_FLOORS=false` (see above).
2. Restore the database backup with the same vault key, and start the API.
3. Enable the migration, and wait for `Seal v2 migration complete`.
4. Raise the Seal floor and then the item AAD floor again (with the keyring on, remove `KEYNEST_VAULT_AUTOMATIC_FLOORS=false` instead), and restart.

## Local smoke run (development Compose)

This run exercises the rollout on your own machine with the local Compose stack (`deploy/docker-compose.yml`, PostgreSQL and the demo vault key). It is a manual check, and it touches no deployed environment. Run the commands from the repository root.

CI runs a similar rollout on every change, in the "Packaged Compose smoke" job (#449). With the keyring off, as on Render, it starts a fresh installation with the v2 writer and runs the full Compose smoke (setup, items, export and restore). It then saves items with the v1 writer, turns on the v2 writer with the migration, and raises both floors. After the migration and again after the floors, it checks that the saved items open with the same password, on item AAD v2. The refused starts in steps 2 and 5 below are covered by Manager tests, not by this CI run.

`C` is shorthand for a Compose project of its own (`keynest-smoke`). It is separate from your normal local stack (`keynest-local`), so step 6 cannot delete that stack's data. Both use ports 8080 and 5432, so first stop any running local stack: `docker compose -p keynest-local -f deploy/docker-compose.yml stop`.

```bash
C="docker compose -p keynest-smoke -f deploy/docker-compose.yml"
export KEYNEST_KEYRING_ENABLED=false
```

On Windows, in PowerShell, define the same shorthand as a function, and a second one that clears the rollout settings:

```powershell
function C { docker compose -p keynest-smoke -f deploy/docker-compose.yml @args }
function Clear-SealSettings { Remove-Item Env:KEYNEST_VAULT_SEAL_FORMAT, Env:KEYNEST_VAULT_SEAL_FLOOR, Env:KEYNEST_VAULT_AAD_FLOOR, Env:KEYNEST_VAULT_SEAL_MIGRATION_ENABLED -ErrorAction SilentlyContinue }
$env:KEYNEST_KEYRING_ENABLED = "false"
```

Then write `C` where the steps write `$C`. PowerShell keeps a variable for the rest of the session, so where a step puts settings in front of a command (`KEYNEST_VAULT_SEAL_FORMAT=v2 $C up -d`), run `Clear-SealSettings` first, then set each one with `$env:KEYNEST_VAULT_SEAL_FORMAT = "v2"`, then run `C up -d`. Use `Select-String` for `grep`, `Start-Sleep 30` for `sleep 30`, and `curl.exe` for `curl`. If the API stops at startup with `Site list password-rules.json does not match its recorded digest`, the checkout has Windows line endings; [local setup](local-setup.md#prerequisites-and-first-startup) gives the fix.

The rollout is about the environment vault key, so the run keeps the keyring off. With the keyring on, the default, a new installation writes Seal v2 on item AAD v3 from the start ([keyring](keyring.md)).

Startup failures take 10 to 30 seconds to appear in the log. Steps 2 and 5 therefore wait before searching it.

1. **v1 era.** Start the stack with defaults and the Web app (`npm start`, then <http://localhost:4200>).

   ```bash
   $C up --build -d
   ```

   Create the first owner with the setup token from `$C logs manager-api | grep "KEYNEST SETUP TOKEN"` (see the README quickstart for the rest). Then add three or four Vault items. Reveal one to confirm it opens. Then check the database: every row should show `seal_version` 1 and `aad_version` 3 (item AAD v3, because the item details are sealed; with `KEYNEST_VAULT_METADATA=plain` it shows 1, as before).

   ```bash
   $C exec postgres psql -U keynest -d keynest -c "SELECT seal_version, aad_version, count(*) FROM vault_items GROUP BY 1, 2"
   ```
2. **A refused combination.** The floor without the v2 writer must stop startup.

   ```bash
   KEYNEST_VAULT_SEAL_FLOOR=v2 $C up -d
   sleep 30
   $C logs manager-api | grep "seal-floor=v2 requires"
   ```
3. **v2 writer and migration.**

   ```bash
   KEYNEST_VAULT_SEAL_FORMAT=v2 KEYNEST_VAULT_SEAL_MIGRATION_ENABLED=true $C up -d
   $C logs -f manager-api | grep "Seal v2 migration"
   ```

   Within a few seconds the log should show `Seal v2 migration complete: N rows migrated in the last pass, none pending.` Press Ctrl+C to stop following it. Rerun the query from step 1: every row should now show `seal_version` 2 and `aad_version` 3 (2 with `KEYNEST_VAULT_METADATA=plain`). Reveal every item in the Web app and add one more item.
4. **Raise the floors.**

   ```bash
   KEYNEST_VAULT_SEAL_FORMAT=v2 KEYNEST_VAULT_SEAL_FLOOR=v2 KEYNEST_VAULT_AAD_FLOOR=v2 $C up -d
   ```

   The API starts. Every item still reveals, and export and restore still work.
5. **Floor with pending rows.** Plant a pending row by marking one item as unrecorded. Restarting with the floor raised must then fail and report a count of one pending item. Finish by running step 3 again, then step 4. That rerun logs `0 rows migrated in the last pass, none pending.`, because a row that is already v2 is only re-recorded, not re-encrypted. Then rerun the query from step 1: every row must show `seal_version` 2 and `aad_version` 3 (2 with `KEYNEST_VAULT_METADATA=plain`), with none left empty. If no migration line appears within a minute, check that the floors from step 4 are not still set (in PowerShell, run `Clear-SealSettings` first): with a floor raised and a row pending, the API refuses to start and runs no migration.

   ```bash
   $C exec postgres psql -U keynest -d keynest -c "UPDATE vault_items SET seal_version = NULL WHERE id = (SELECT id FROM vault_items LIMIT 1)"
   $C restart manager-api
   sleep 30
   $C logs manager-api | grep "seal-floor=v2 refused: 1 vault items"
   ```
6. **Clean up.** This deletes the `keynest-smoke` database volume and everything in it. Your `keynest-local` stack is untouched.

   ```bash
   $C down -v
   ```

Report what you saw in the issue that tracks the smoke run.

## Going back

- **Floors.** Set `KEYNEST_VAULT_AAD_FLOOR=v1`, then `KEYNEST_VAULT_SEAL_FLOOR=v1`, and restart. v1 envelopes and item AAD v1 rows open again, which also re-opens the downgrade risk below.
- **Writer.** Set the format back to `v1` (after lowering the floors) and restart. Rows already on v2 stay v2 and still open. Items changed or restored after that, without the keyring's data keys, are rewritten as Seal v1 on item AAD v1, so they lose the generation binding until the migration moves them again.
- **Binary.** A build without v2 support cannot open v2 rows, and a build without item AAD v2 support cannot open rows written by this release with Seal v2. After any such write, do not roll back to such a build unless you also restore a database backup taken before those writes began. Items changed after that backup are lost. A build before ADR-0035 cannot open rows on item AAD v3: take the [way back](metadata-sealing.md#going-back-to-an-earlier-release) first.
- **Portable export.** Owners can carry items through a `.keynest` export, which stays on Seal v1. It is per owner and needs each owner's file passphrase.

## Limits

- **Downgrade before the floors.** Until the Seal floor is raised, a database writer can replace a v2 envelope with an older v1 envelope of the same item. Until the item AAD floor is raised, a writer can put back an item AAD v1 envelope from before the migration and set `aad_version` to 1.
- **Whole-row rollback.** Item AAD v2 alone does not detect a writer who puts back an older envelope together with its own older generation: that row opens. The rollback anchor ([ADR-0025](../architecture/decisions/ADR-0025-vault-rollback-detection.md) §2, on by default with the keyring) detects it on read. Item AAD v2 makes revealed generations authenticated for the browser check that follows.
- **Export and restore snapshots.** A migration that rewrites a row between an export preview and its download, or between a restore preview and its confirmation, changes the snapshot. The download is then refused, or the restore answers `RESTORE_CHANGED`, and the preview must be repeated.
- **Legacy AAD evidence.** A legacy row's caller AAD is its bare policy ID.
  - Before item AAD v1, Manager resolved every item policy through the bundled registry. That registry held only the schema-validated `keynest.default.v1` (commits 74f40228 to 03c9a6c5, #68), and it refused unknown IDs. So no policy ID Manager wrote contains `/`.
  - Every v2 AAD starts with `keynest-seal/v2` and contains NUL bytes (the suite high byte and the v2.0 flags). `policy_id` is a PostgreSQL `VARCHAR`, which cannot hold NUL, so even a database writer cannot make a legacy policy ID equal a v2 AAD.
  - Therefore a v2 body re-encoded as a v1 envelope in a legacy row cannot authenticate. `LegacyPolicyIdSealPrefixTest` pins this.
