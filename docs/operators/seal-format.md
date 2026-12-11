# Seal format rollout (ADR-0024)

The Manager stores each vault password in a Seal envelope. [ADR-0024](../architecture/decisions/ADR-0024-seal-v2-envelope.md) adds Seal v2, which also authenticates the envelope header (key ID, suite, flags). This page covers the three operator settings, the rollout order, database-backup restores and the limits that remain.

| Setting (Docker environment variable) | Default | Effect |
| --- | --- | --- |
| `keynest.vault.seal-format` (`KEYNEST_VAULT_SEAL_FORMAT`) | `v1` | Format of new writes: new items, password updates, restored items and migrated rows. |
| `keynest.vault.seal-migration.enabled` (`KEYNEST_VAULT_SEAL_MIGRATION_ENABLED`) | `false` | Runs the migration to v2 in the background. Requires `seal-format=v2`. |
| `keynest.vault.seal-migration.batch-size` (`KEYNEST_VAULT_SEAL_MIGRATION_BATCH_SIZE`) | `100` | Rows per batch, 1 to 1000. |
| `keynest.vault.seal-migration.interval-millis` (`KEYNEST_VAULT_SEAL_MIGRATION_INTERVAL_MILLIS`) | `5000` | Pause between batches, 100 to 3,600,000 ms. |
| `keynest.vault.seal-floor` (`KEYNEST_VAULT_SEAL_FLOOR`) | `v1` | Lowest format any read accepts. `v2` refuses v1 envelopes. Requires `seal-format=v2` and a finished migration. |

Invalid values or combinations stop startup.

## How it works

- **Reads** accept v1 and v2 until the floor is raised. Then every read path refuses v1: reveal, export, restore comparison and the duplicate check.
- **The floor is configuration, not data.** A database writer cannot lower it. `vault_items.seal_version` only records each row's format for progress and the startup check. Reads always parse the envelope itself, so a row whose v1 envelope is recorded as v2 is still refused under the floor.
- **The migration** walks the rows that are not yet v2 on item AAD v1, in id order and bounded batches. Each row is handled in its own transaction under the owner's lock, the same lock user edits take:
  - the envelope is opened with the row's recorded AAD (the legacy policy ID, or item AAD v1);
  - the same plaintext is sealed as v2 under item AAD v1;
  - `aad_version` is set to item AAD v1.

  Legacy rows therefore also gain their per-item binding. Labels, expiry and `updated_at` do not change.
- **Progress survives restarts.** A migrated row leaves the pending set, so a restarted or second API instance carries on where the rows left off and never re-encrypts a finished row.
- **Failures** (for example an envelope that does not open with the configured key) roll back that row only. The row stays pending and is retried on the next pass. The log reports counts only:
  - `Seal v2 migration pass: … rows migrated, … rows could not be migrated, … rows pending.` With the keyring moving rows to data keys, the same lines say `Keyring migration` ([keyring](keyring.md#moving-an-upgraded-installation-to-data-keys)).
  - `Seal v2 migration complete: … none pending.` once nothing is left.
- **Startup with `seal-floor=v2`** refuses while any row is still pending by its recorded format and AAD version, and names how many. It is an operator safety check; the read-time refusal is the security control.
- **What stays on v1.**
  - Portable `.keynest` backups stay on Seal v1 (container profile 1), and restoring one reseals each item under the receiving build's writer.
  - The public tools demo stays on v1.
- **Key ID rule.** With `seal-format=v2`, startup refuses a `keynest.vault.key-id` that is not 1 to 255 UTF-8 bytes without NUL.

## Rollout

1. Every API instance that shares the database must run a build that reads v2 before any instance writes v2; older builds fail on v2 rows. Before enabling the migration or the floor, every instance must also run a V14-aware build (this release or later). Older builds do not maintain `seal_version`.
2. Back up the database. Keep the vault key and key ID separately ([database migrations](database-migrations.md)).
3. Set `KEYNEST_VAULT_SEAL_FORMAT=v2` and `KEYNEST_VAULT_SEAL_MIGRATION_ENABLED=true`, then restart.
4. Wait for `Seal v2 migration complete`. If rows could not be migrated, find them, fix or delete them, and let the next pass retry them. To find them, use `SELECT id FROM vault_items WHERE seal_version IS DISTINCT FROM 2 OR aad_version IS DISTINCT FROM 1`. The usual cause is a wrong vault key.
5. Set `KEYNEST_VAULT_SEAL_FLOOR=v2`, optionally turn the migration off, and restart. Startup confirms that nothing is pending.

## Restoring a database backup with a raised floor

A database backup taken before the floor was raised brings back v1 rows. The API then refuses to start with `seal-floor=v2`. This procedure is rehearsed end to end by `VaultSealRolloutRehearsalTest`:

1. Set `KEYNEST_VAULT_SEAL_FLOOR=v1` (keep `KEYNEST_VAULT_SEAL_FORMAT=v2`).
2. Restore the database backup with the same vault key, and start the API.
3. Enable the migration, and wait for `Seal v2 migration complete`.
4. Raise the floor again and restart.

## Local smoke run (development Compose)

This run exercises the rollout on your own machine with the local Compose stack (`deploy/docker-compose.yml`, PostgreSQL and the demo vault key). It is a manual check, and it touches no deployed environment. Run the commands from the repository root.

`C` is shorthand for a Compose project of its own (`keynest-smoke`). It is separate from your normal local stack (`keynest-local`), so step 6 cannot delete that stack's data. Both use ports 8080 and 5432, so first stop any running local stack: `docker compose -p keynest-local -f deploy/docker-compose.yml stop`.

```bash
C="docker compose -p keynest-smoke -f deploy/docker-compose.yml"
```

Startup failures take 10 to 30 seconds to appear in the log. Steps 2 and 5 therefore wait before searching it.

1. **v1 era.** Start the stack with defaults and the Web app (`npm start`, then <http://localhost:4200>).

   ```bash
   $C up --build -d
   ```

   Create the first owner with the setup token from `$C logs manager-api | grep "KEYNEST SETUP TOKEN"` (see the README quickstart for the rest). Then add three or four Vault items. Reveal one to confirm it opens. Then check the database: every row should show `seal_version` 1 and `aad_version` 1.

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

   Within a few seconds the log should show `Seal v2 migration complete: N rows migrated in the last pass, none pending.` Press Ctrl+C to stop following it. Rerun the query from step 1: every row should now show `seal_version` 2 and `aad_version` 1. Reveal every item in the Web app and add one more item.
4. **Raise the floor.**

   ```bash
   KEYNEST_VAULT_SEAL_FORMAT=v2 KEYNEST_VAULT_SEAL_FLOOR=v2 $C up -d
   ```

   The API starts. Every item still reveals, and export and restore still work.
5. **Floor with pending rows.** Plant a pending row by marking one item as unrecorded. Restarting with the floor raised must then fail and report a count of one pending item. Finish by running step 3 again, then step 4. That rerun logs `0 rows migrated in the last pass, none pending.`, because a row that is already v2 is only re-recorded, not re-encrypted.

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

- **Floor.** Set `KEYNEST_VAULT_SEAL_FLOOR=v1` and restart. v1 envelopes open again, which also re-opens the downgrade risk below.
- **Writer.** Set the format back to `v1` (after lowering the floor) and restart. Rows already on v2 stay v2 and still open.
- **Binary.** A build without v2 support cannot open v2 rows. After any v2 write, do not roll back to such a build unless you also restore a database backup taken before v2 writes began. Items changed after that backup are lost.
- **Portable export.** Owners can carry items through a `.keynest` export, which stays on Seal v1. It is per owner and needs each owner's file passphrase.

## Limits

- **Downgrade before the floor.** Until the floor is raised, a database writer can replace a v2 envelope with an older v1 envelope of the same item.
- **Same-format rollback.** Replacing an envelope with an older envelope of the same format and item is not detected, even with the floor raised. This is an open T05 residual risk and needs a separate design.
- **Export and restore snapshots.** A migration that rewrites a row between an export preview and its download, or between a restore preview and its confirmation, changes the snapshot. The download is then refused, or the restore answers `RESTORE_CHANGED`, and the preview must be repeated.
- **Legacy AAD evidence.** A legacy row's caller AAD is its bare policy ID.
  - Before item AAD v1, Manager resolved every item policy through the bundled registry. That registry held only the schema-validated `keynest.default.v1` (commits 74f40228 to 03c9a6c5, #68), and it refused unknown IDs. So no policy ID Manager wrote contains `/`.
  - Every v2 AAD starts with `keynest-seal/v2` and contains NUL bytes (the suite high byte and the v2.0 flags). `policy_id` is a PostgreSQL `VARCHAR`, which cannot hold NUL, so even a database writer cannot make a legacy policy ID equal a v2 AAD.
  - Therefore a v2 body re-encoded as a v1 envelope in a legacy row cannot authenticate. `LegacyPolicyIdSealPrefixTest` pins this.
