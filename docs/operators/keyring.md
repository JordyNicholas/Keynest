# Keyring and the Keynest state directory (ADR-0026)

[ADR-0026](../architecture/decisions/ADR-0026-keyring-and-rotation.md) moves the vault key out of the environment and into a keyring file, whose master keys wrap each user's own data key. This page covers the state directory, the keyring file, the import of the current environment key, per-user data keys, the migration of existing items to them, manual master key rotation, backup confirmation, data key rotation, the scheduled master key rotation, the compromise procedure, unlock at startup, the retention of retired keys, keyring backup and restore, the rotation drill, and the rollback anchor.

**Status.** The keyring is **on by default**. A new installation needs no `KEYNEST_VAULT_KEY_HEX`: its first start creates the keyring, and every user's items are sealed with that user's own data key. An upgraded installation imports its environment key at the first start with this version (below). Switch the keyring off only on a host without a persistent disk ([below](#hosts-without-a-persistent-disk)), and switch it off **before** you upgrade such a host: once data keys exist, Keynest refuses to start without the keyring file. Data key rotation by one-time code, the scheduled master key rotation, the compromise procedure and the opt-in [unlock at startup](#unlock-at-startup) are part of the second slice (below).

| Setting (Docker environment variable) | Default | Effect |
| --- | --- | --- |
| `keynest.keyring.enabled` (`KEYNEST_KEYRING_ENABLED`) | `true` | Keeps the vault key in a keyring file in the state directory. `false` only on a host without a persistent disk. |
| `keynest.state-dir` (`KEYNEST_STATE_DIR`) | see below | The Keynest state directory. |
| `keynest.keyring.cache.max-entries` (`KEYNEST_KEYRING_CACHE_MAX_ENTRIES`) | `1024` | The most unwrapped data keys kept in memory. |
| `keynest.keyring.cache.idle-timeout` (`KEYNEST_KEYRING_CACHE_IDLE_TIMEOUT`) | `10m` | How long an unused data key stays in memory. |
| `keynest.keyring.migration.enabled` (`KEYNEST_KEYRING_MIGRATION_ENABLED`) | `false` | Moves an upgraded installation's items to per-user data keys (below). |
| `keynest.keyring.legacy-floor` (`KEYNEST_KEYRING_LEGACY_FLOOR`) | `allow` | `refuse` stops reading the legacy key, after the migration (below). |
| `keynest.keyring.rotate` (`KEYNEST_KEYRING_ROTATE`) | empty | `request`, then a one-time code: rotates the master key (below). |
| `keynest.keyring.rotation.cron` (`KEYNEST_KEYRING_ROTATION_CRON`) | `0 0 4 1 1,7 *` | When the master key rotates on its own, as a 6-field cron expression in server time, or `-` for never (below). |
| `keynest.keyring.rotate-unbacked` (`KEYNEST_KEYRING_ROTATE_UNBACKED`) | empty | A one-time code: rotates even though no confirmed backup holds the next key (below). |
| `keynest.keyring.backup-confirmed` (`KEYNEST_KEYRING_BACKUP_CONFIRMED`) | empty | `request`, then a one-time code: records a backup of the state directory (below). |
| `keynest.keyring.rotate-data-keys` (`KEYNEST_KEYRING_ROTATE_DATA_KEYS`) | empty | `request`, then a one-time code: gives users new data keys (below). |
| `keynest.keyring.scope` (`KEYNEST_KEYRING_SCOPE`) | empty (`all`) | Whose data keys `rotate-data-keys` rotates: `all`, or one user ID. |
| `keynest.keyring.compromise` (`KEYNEST_KEYRING_COMPROMISE`) | empty | `request`, then a one-time code: replaces every master key and data key after a suspected leak (below). |
| `keynest.keyring.reseal.interval-millis` (`KEYNEST_KEYRING_RESEAL_INTERVAL_MILLIS`) | `30000` | How often the background reseal moves items off retiring data keys, 1000 to 3600000 (below). |
| `keynest.keyring.retired-retention` (`KEYNEST_KEYRING_RETIRED_RETENTION`) | `365d` | How long a retired master key keeps its bytes (below). |
| `keynest.keyring.backup-warning-after` (`KEYNEST_KEYRING_BACKUP_WARNING_AFTER`) | `30d` | How long after the last confirmed backup the API warns that one is due, `1d` to `365d` ([below](#when-a-backup-is-due)). |
| `keynest.keyring.backup` (`KEYNEST_KEYRING_BACKUP`) | empty | A file path: writes an encrypted keyring backup there, then stops (below). |
| `keynest.keyring.backup-passphrase-file` (`KEYNEST_KEYRING_BACKUP_PASSPHRASE_FILE`) | empty | The file holding the keyring backup passphrase, for a backup or a restore. |
| `keynest.keyring.restore` (`KEYNEST_KEYRING_RESTORE`) | empty | `request`, then a one-time code: restores a keyring backup (below). |
| `keynest.keyring.restore-from` (`KEYNEST_KEYRING_RESTORE_FROM`) | empty | The keyring backup file to restore. |
| `keynest.keyring.unlock` (`KEYNEST_KEYRING_UNLOCK`) | `none` | `passphrase` locks the keyring file with an unlock secret ([below](#unlock-at-startup)). |
| `keynest.keyring.unlock-file` (`KEYNEST_KEYRING_UNLOCK_FILE`) | empty | The file holding the unlock secret. Without it, a start from a terminal asks for the secret. |
| `keynest.keyring.unlock-change` (`KEYNEST_KEYRING_UNLOCK_CHANGE`) | empty | `request`, then a one-time code: locks the file, changes the secret or unlocks it (below). |
| `keynest.keyring.new-unlock-file` (`KEYNEST_KEYRING_NEW_UNLOCK_FILE`) | empty | The file holding the new unlock secret, for `unlock-change`. |
| `keynest.vault.anchor.enabled` (`KEYNEST_VAULT_ANCHOR_ENABLED`) | empty (on with the keyring) | Records every vault write in the rollback anchor and checks every read ([below](#the-rollback-anchor)). `false` turns it off; `true` while the keyring is off refuses startup. |
| `keynest.vault.anchor.reanchor` (`KEYNEST_VAULT_ANCHOR_REANCHOR`) | empty | For one start only: the one-time code that accepts the database as the anchor ([below](#the-rollback-anchor)). |
| `keynest.vault.anchor.compaction.cron` (`KEYNEST_VAULT_ANCHOR_COMPACTION_CRON`) | `0 30 3 * * *` | When the anchor logs are compacted: a 6-field cron expression, seconds first, in server time; `-` turns it off ([below](#the-rollback-anchor)). |
| `keynest.vault.anchor.compaction.min-records` (`KEYNEST_VAULT_ANCHOR_COMPACTION_MIN_RECORDS`) | `1000` | Records a log needs after its last snapshot before a run compacts it; at least 1. |

## The state directory

The state directory is Keynest's one location for security state that must not live in the database ([ADR-0025 part 2](../architecture/decisions/ADR-0025-vault-rollback-detection.md), accepted through ADR-0026). It is opened while the keyring is on, which is the default.

**Where it is.**
- **Docker:** `/var/lib/keynest/state`. The API image creates it owned by its user (uid 10001) with mode `0700`, and sets `KEYNEST_STATE_DIR`. The `docker` Spring profile uses that path by default too, so running the JAR with the `docker` profile outside the image needs `KEYNEST_STATE_DIR` set to an existing owner-only directory. Both Compose files mount the named volume `keynest_state` there. It is separate from the database volume, so a database backup never contains it.
- **Outside Docker, with a persistent database:** `~/.keynest/state`, created with mode `0700` when missing.
- **With the in-memory H2 database** (the development default, a `jdbc:h2:mem:` URL): a new temporary directory with an unpredictable name and owner-only permissions. It is removed when the API stops; nothing removes it after a crash. The database itself does not survive a restart either.
- **A configured path** must already exist. Keynest creates only its defaults.

**Bind mounts.** If you mount a host directory instead of the named volume, create it first as the API user:

```sh
sudo install -d -o 10001 -g 10001 -m 0700 /srv/keynest/state
```

**Startup checks.** Each failed check stops startup with a message that names it:
- the directory exists, or can be created at a default location;
- it is a real directory, not a symbolic link;
- the file system supports POSIX permissions (Windows and some network file systems are refused);
- it is owned by the API's user;
- it has no group or other permissions;
- no other process holds its lock (below).

**One instance at a time.** At startup the API takes an operating-system lock on `state.lock` in the directory. The lock is released when the process ends, also when it is killed, so there is never a stale lock to remove. A second API against the same directory refuses to start. So:
- stop the old instance before starting the new one when you deploy (`Recreate`, not a rolling update);
- do not put the state directory on NFS or another shared network file system.

**One keyring-on instance per database.** The state directory lock cannot see a copy of the directory on another host. So with the keyring on, the API also holds the installation claim, a row in the database (Flyway V19, ADR-0027 §8). It renews the claim every 15 seconds for 60, and releases it when it stops cleanly. A second keyring-on API against the same database waits up to 65 seconds for the claim to end, then refuses to start with a message that names the claim. This includes one-off starts such as `docker compose run`, so stop the service first, as the sections below already say. After a crash the next start waits at most 60 seconds.

Each claim taken raises a fence number, stored with the claim holder, that every vault write and every keyring job transaction checks before it commits; keyring jobs also check it before they start. If a renewal fails (for example the database cannot be reached) or comes more than 30 seconds late (for example the process was paused), the instance refuses vault writes (`503 INSTANCE_CLAIM_LOST`) and keyring jobs, logs `Installation claim lost`, and exits with status 70, so your orchestrator restarts it. On PostgreSQL a takeover waits for any write that checked the old number, so an instance that lost the claim never commits a write after another took over. With the keyring off nothing is claimed. On the in-memory H2 database a takeover does not wait for running writes; H2 is for development only. Restoring the database from a backup taken while an instance was running brings back that instance's claim, so the next start may wait up to 60 seconds for it to end.

**How files are written.** Every file is replaced atomically: Keynest writes a temporary file, syncs it, renames it over the old one and syncs the directory. Files have mode `0600`, subdirectories `0700`. Nothing in the directory is ever logged.

## The keyring file

The keyring lives in `keyring/keyring.v1` inside the state directory. It holds:
- an active master key and a pending master key (the key the next rotation will use);
- after rotations, **retiring** and **retired** master keys (below);
- the imported environment key, as the **legacy** key, with its existing key ID, when there was one to import;
- for each key, when it was created and since when it is in its state;
- a random epoch, an operation counter and the date of the last confirmed backup.

The file is written in format version 2. Keynest still reads version 1 files, written before rotation existed, and rewrites them as version 2 at the next keyring change. An earlier Keynest version refuses a version 2 file, so going back to it needs the state directory backup taken before the upgrade.

A SHA-256 checksum detects damage. A file with a bad checksum, an unknown format or broken keyring rules stops startup, and Keynest never regenerates it. In the default mode the file is protected by its permissions only. With the opt-in [unlock at startup](#unlock-at-startup), it is also encrypted under a secret you keep elsewhere.

**It is a secret.** Anyone who can read the keyring file can read the vault, like anyone who has `KEYNEST_VAULT_KEY_HEX` today. Keep the state directory on a persistent volume and back it up separately from the database: write a [keyring backup](#keyring-backups) after the keyring is created and after every rotation, keep it apart from database backups, and confirm it ([Confirming a backup](#confirming-a-backup)).

## Turning it on

**First start.** With the keyring on and no keyring file:
1. If per-user data keys exist (below), startup refuses, **even with `KEYNEST_VAULT_KEY_HEX` set**: only the lost keyring's master keys can open those items. [Restore the keyring backup](#restoring-a-keyring-backup). Keynest never writes a new keyring in this case.
2. If vault items exist and `KEYNEST_VAULT_KEY_HEX` is not set, startup refuses: without the key, the items could never be opened. Restore the keyring file, or set the key.
3. Keynest creates the keyring and logs the file's path with a reminder to keep it on a persistent volume and back it up. If `KEYNEST_VAULT_KEY_HEX` is set, it is imported with `KEYNEST_VAULT_KEY_ID` as the legacy key. A new installation does not need it: its keyring then holds master keys only.

The key ID must not start with `mk:` or `dk:`, which the keyring reserves, and must be 1 to 255 UTF-8 bytes without NUL. The documented demo key is imported with a demo mark. The `prod` and `production` profiles refuse a keyring that holds a demo-marked key, and so does any configuration that forbids the demo key (`keynest.vault.allow-demo-key=false`; the Docker profile sets it from `KEYNEST_ALLOW_DEMO_VAULT_KEY`, which defaults to `false`), even after the environment key is removed. Keynest refuses such a key before it writes any keyring file.

**Later starts.** The keyring copy of the key is the one used.
- If `KEYNEST_VAULT_KEY_HEX` is still set, it and `KEYNEST_VAULT_KEY_ID` must match the legacy key exactly, or startup refuses. A changed environment key is therefore never used by mistake. The message does not say which value differs and never shows either one.
- You may remove `KEYNEST_VAULT_KEY_HEX` once you have a backup of the state directory. Startup then logs that the legacy key comes from the keyring. In this step, keep an offline copy of the key's hex value anyway: turning the keyring off, or going back to a Keynest version without it, needs the key in the environment again, and Keynest has no command yet that exports it from the keyring file.

**Turning it off again** is refused once per-user data keys exist (a row in `user_data_keys` or an item sealed with one): those items open only with the keyring. Until then, an upgraded installation can still turn it off; set the key back in the environment first.

**Saved AI provider keys.** Until data keys are in use, owners can't save an AI provider key (`409 AI_KEY_CUSTODY_NOT_READY`). Keys saved while the keyring was off are not used once it is on, and are deleted within about an hour; their owners save them again.

**Run tokens** ([ADR-0043](../architecture/decisions/ADR-0043-keynest-run.md)) follow the same rule: until data keys are in use, owners can't make one (`409 RUN_TOKEN_CUSTODY_NOT_READY`), and tokens made while the keyring was off stop working once it is on and are deleted within about an hour.

## Per-user data keys

With the keyring on, each user's items can be sealed with that user's own 256-bit **data key**. The data key is stored in the database table `user_data_keys`, wrapped (encrypted and bound to the user and the key's ID) under the keyring's active master key. Only the wrapped form is ever stored, and nothing about it is logged.

**Which installations use them.** Keynest looks at the stored items at startup:
- When no item uses the legacy key, which is always the case on a **new installation**, every new or changed item is sealed with its owner's data key, always in the Seal v2 format whatever `keynest.vault.seal-format` says. The log says "New vault items are sealed with per-user data keys, always as Seal v2."
- On an **upgraded installation**, whose items use the legacy key, new items keep using the legacy key and the configured Seal format, exactly as before, until you turn on the migration (below).
- Once any data key exists, new items always use data keys. Items under the legacy key that appear later, for example from an older database backup, never move writes back to the legacy key; the log warns with their count.

**How they work.**
- A user's first data key is created with their first vault write, in the same database transaction. Each user has exactly one active data key.
- Every encryption is counted. After 2^28 (268,435,456) encryptions the key is retired and the next write creates a new one; items sealed with the old key still open with it. The retired key is dropped from memory at that point.
- A read uses the key that the item's envelope names, and looks it up only among the item owner's own data keys. An item that names another user's key, or a key of the wrong kind, is refused.
- Unwrapped data keys stay in memory only, at most `keynest.keyring.cache.max-entries` of them, and each is dropped within a minute after `keynest.keyring.cache.idle-timeout` without use. They are cleared at shutdown.
- Deleting an account deletes its data keys with it.

**Startup checks.** Once data keys exist, Keynest refuses to start when the keyring file is missing (even with `KEYNEST_VAULT_KEY_HEX` set), when the keyring is switched off, or when a stored data key is wrapped with a master key that the keyring file does not have, which means a keyring backup from another installation or another time was restored. Restore the keyring backup that belongs to this database.

## Moving an upgraded installation to data keys

An upgraded installation moves its stored items from the legacy key to per-user data keys in four steps. Only step 1 needs a change from you: when the migration reports none pending, Manager raises the three floors of steps 2 to 4 itself and records them in the state directory ([floors Manager raises itself](seal-format.md#floors-manager-raises-itself)). The Seal and item AAD floors apply at once; the legacy floor applies at the next restart, and from then on `KEYNEST_VAULT_KEY_HEX` and `KEYNEST_VAULT_KEY_ID` are not read and can be removed. A new installation reaches the same state at its second start. Setting the floors as below as well is still allowed and changes nothing. Each step is a configuration change and a restart; back up the database and the state directory before you start. With the [rollback anchor](#the-rollback-anchor) on, the default, confirm its first anchor before step 1: the migration's writes are then recorded like any other.

1. **Migrate.** Set `keynest.keyring.migration.enabled=true` (`KEYNEST_KEYRING_MIGRATION_ENABLED=true`) together with `keynest.vault.seal-format=v2`. Startup refuses the migration without the keyring on or with the v1 writer. From that start, every new or changed item uses its owner's data key, and the [Seal migration](seal-format.md) runs in the background, with its batch size and interval settings. Each row goes to one target in one step: Seal v2, item AAD v2 (bound to the row's generation, ADR-0025 §1) and its owner's data key. Rows are never moved back, the pass resumes after a restart from the rows themselves, and a user's edit and the migration of the same row never overwrite each other (both take the owner's lock). When no row is left, the log says "Keyring migration complete" and names the next three settings.
2. **Raise the Seal floor.** Set `keynest.vault.seal-floor=v2`, as in the [Seal rollout](seal-format.md#rollout). Startup refuses it while any row is not yet Seal v2 or is still on the legacy AAD.
3. **Raise the item AAD floor.** Set `keynest.vault.aad-floor=v2` (`KEYNEST_VAULT_AAD_FLOOR=v2`). Startup refuses it without the Seal floor at v2, and while any row is below item AAD v2, with their count. An installation that finished the migration with an earlier release has rows on item AAD v1: run the migration again first.
4. **Raise the legacy floor.** Set `keynest.keyring.legacy-floor=refuse` (`KEYNEST_KEYRING_LEGACY_FLOOR=refuse`). Startup refuses it without the Seal floor at v2, and while any stored item still uses the legacy key, with their count. From then on:
   - the legacy key is no longer used: it is not given to the vault, and any read of an item under it is refused with a fixed message. Its bytes stay in the keyring file, and in memory with the rest of the file, until a later step removes them after a retention period;
   - `KEYNEST_VAULT_KEY_HEX` and `KEYNEST_VAULT_KEY_ID` are not read, so you can remove them; a value left there is ignored and never compared. Both Compose files treat them as optional;
   - an item put back under the legacy key, for example by restoring an older database backup, stops startup until you lower the floor and migrate again. A migration start also finds rows recorded as on a data key whose envelope uses the legacy key, logs their count and moves them. A row that does not open is counted in the log, stays where it is and keeps the floor refused: restore it from a matching backup.

Once data keys are in use, the [Seal migration](seal-format.md) (`keynest.vault.seal-migration.enabled`) also moves rows to data keys, since new items already use them. You can leave `keynest.keyring.migration.enabled` on after step 1; with nothing left to move, a pass visits no rows. The legacy key stays in the keyring file for now: removing it after a retention period is a later step.

**Going back.** Lowering `keynest.keyring.legacy-floor` to `allow` loads the legacy key again from the keyring. Turning the migration off does not move items back: items already on data keys stay there, and new items keep using data keys.

**Backups.** A database backup now holds the wrapped data keys, and only the keyring file can unwrap them. Keep both backups, separately: either one alone cannot open the vault, and losing the keyring file loses every item sealed with a data key.

## One-time codes

Keyring operations that change keys are confirmed with a one-time code, so that a setting left in place, or a configuration copied from elsewhere, never repeats them:

1. **Request.** Start once with the action's setting set to `request`. The start writes the code to `keyring/codes/<action>.code` in the state directory and stops with an error that names the file. Nothing else changes.
2. **Perform.** Start once with the setting set to the code. Letters may be lower or upper case. The start checks the code, performs the action, counts it in the keyring's operation counter and deletes the code file.
3. **Remove the setting.** A used code no longer matches, so a code left set stops every later start with a message that says so.

**Where codes are shown.** Codes are never written to the log, and never shown in an error message: the log says only that a code was issued, for which action, and the file's path. The code file has mode `0600` in a `keyring/codes/` directory with mode `0700`, like the rest of the state directory. It is written atomically; the code is on its `code=` line, and the other lines record the action, epoch and operation counter it was made for.

**When codes stop working.** A code works only until the next keyring operation. Any start whose operation counter or epoch no longer matches a code file deletes that file, and an action deletes the files it made stale. A second request for the same action writes the same code again until the counter moves; use the latest file. A code for one action never works for another, and a code issued for one scope (`keynest.keyring.scope`) never works for another scope.

**Reading a code with Docker.** Stop the API first: the state directory allows one instance at a time. Then run the request start, read the file and run the start with the code, all with `docker compose run`:

```sh
docker compose stop manager-api
docker compose run --rm -e KEYNEST_KEYRING_BACKUP_CONFIRMED=request manager-api
docker compose run --rm --no-deps --entrypoint cat manager-api /var/lib/keynest/state/keyring/codes/backup-confirmed.code
docker compose run --rm -e KEYNEST_KEYRING_BACKUP_CONFIRMED=<code> manager-api
```

The start with the code keeps running as an API without published ports once the action is done and logged; stop it with Ctrl+C, then start the API as usual with `docker compose up -d manager-api`. Passing the setting with `-e` keeps it out of your `.env` file, so the usual start never sees it. A code typed on the command line can end up in the shell history; it no longer works after its start.

**Backups.** A backup of the state directory taken between a request and its use holds a code that still works. Leave `keyring/codes/` out of backups. Restoring the state directory as files brings back the keyring at its older counter together with any code file of that time, so such a code works again until the next operation.

**Hosts where you cannot read the state directory** cannot use code actions. Such hosts keep the keyring off (below).

## Confirming a backup

Back up the state directory after it is created and after every rotation, then tell Keynest the backup exists:

1. Write a [keyring backup](#keyring-backups), or back the directory up while the API is stopped. Keep a directory copy encrypted and apart from database backups, and leave `keyring/codes/` out.
2. Start with `keynest.keyring.backup-confirmed=request` (`KEYNEST_KEYRING_BACKUP_CONFIRMED=request`) and read `keyring/codes/backup-confirmed.code`.
3. Start with `keynest.keyring.backup-confirmed=<code>`. The keyring records the date of the confirmation, and the log says so.

A confirmation counts for the next rotation when it is later than the moment the pending master key was generated: such a backup holds the key that the rotation will activate. Rotation, backup confirmation, data key rotation, keyring backup and restore cannot be set in the same start: run one per start.

### When a backup is due

With the keyring on, the API warns that a backup is due when:

- no backup was ever confirmed, or the last confirmation is older than `keynest.keyring.backup-warning-after` (`KEYNEST_KEYRING_BACKUP_WARNING_AFTER`, 30 days by default);
- the active master key was made after the last confirmation, as after the [compromise procedure](#the-compromise-procedure) or a rotation with the unbacked-rotation code: no confirmed backup holds the key the Vault uses now;
- the last confirmation is later than the server's clock, which then moved back.

It warns in two places:

- **In the log**, at startup, and once when the warning starts while the API runs (checked every hour). The line says which case applies, for example `No backup of the state directory has been confirmed since <date>`.
- **In the health endpoint:** `GET /actuator/health/backup` answers `{"status":"BACKUP_DUE"}`, and `{"status":"UP"}` once a backup is confirmed within the window. Both answer HTTP 200, and `BACKUP_DUE` never changes the aggregate health or readiness, so an orchestrator does not restart or drain the API for it. Point a monitor that alerts on the status text at it.

A new installation shows the warning from its first start, until its first backup is confirmed. Back up and confirm as above to clear it; the next health check reports UP. Writing a [keyring backup](#keyring-backups) alone does not clear it: only the confirmation does.

The group needs no sign-in, like the other health checks. Anyone who can reach it learns whether the keyring is on and whether a backup is due, and by watching it, roughly when the last one was confirmed. It reveals no key, path or date. Keep the health endpoint behind the private operator path the [runtime page](runtime.md#manager-health-probes) recommends when it need not be public. The warning only shows that nobody confirmed a backup recently: it cannot tell whether a backup restores, so keep running the [rotation drill](#the-rotation-drill). With the keyring off there is no state directory, and the group always reports UP.

**Restoring a state directory backup by copying files back** works only for a backup taken after the last rotation. Startup refuses an older one, because the database already names a key that was still pending in that backup. The key is in the backup, so nothing is lost: move the copied keyring file out of the state directory again and restore a [keyring backup](#restoring-a-keyring-backup) with no keyring file in place, which completes the rotation.

## Rotating the master key

A rotation activates the pending master key, moves the active key to **retiring**, generates a new pending key and re-wraps every data key under the new active key. Data keys and items do not change. A rotation limits how long one master key is in use; it does **not** recover from a leaked key or a leaked state directory backup, since every such backup also holds the pending key. Use [the compromise procedure](#the-compromise-procedure) for that.

1. **Request.** Start with `keynest.keyring.rotate=request` (`KEYNEST_KEYRING_ROTATE=request`). The start writes `keyring/codes/rotate.code`.
   - If no confirmed backup holds the pending key, the error says so plainly and also writes `keyring/codes/rotate-unbacked.code`. Back the state directory up, confirm it (above) and request a new code. Or rotate anyway with both codes, and back up right after: until then, losing the state directory loses the vault.
2. **Rotate.** Start with `keynest.keyring.rotate=<code>`, plus `keynest.keyring.rotate-unbacked=<code>` (`KEYNEST_KEYRING_ROTATE_UNBACKED`) when step 1 asked for it. The acknowledgement is refused when a confirmed backup holds the key, and a rotation without it is refused when none does. The keyring file is written atomically before anything else changes. The log names the new active key and the retiring one, and asks for a backup.
3. **Re-wrap.** In the same start, before the API serves requests, Keynest re-wraps every data key that is not under the active key, 200 rows per database transaction. Progress is judged by the master key ID inside each wrapped key, never by the `master_key_id` column, so an edited column cannot make a row look finished. A row is only replaced if it is still the one read, so a concurrent change is never overwritten. If the start stops halfway, the next start goes on with the rows that are left.
4. **Retire.** When every `user_data_keys` row is under the active key and unwraps with it, the retiring key becomes **retired**. A row that cannot be re-wrapped, or that names the active key but does not unwrap with it, is counted in the log as a warning and keeps the old key retiring; restore it from a matching database backup.
5. **Back up** the state directory and confirm it.

The keyring file holds at most 64 master keys. Retired keys keep their place after losing their bytes, so after about 60 rotations the request start refuses with a message that says so.

**Every start** also re-wraps any data key that is not under the active key, for example after a database backup was restored. A retired key that restored rows still name, and that cannot be re-wrapped, goes back to retiring until they move.

## Scheduled rotation

The running API also rotates the master key on a schedule, so the key in use changes at least twice a year without anyone starting Keynest by hand. The default runs at 04:00 on 1 January and 1 July, in the server's time zone (UTC in a container that sets no `TZ`).

- **The schedule** is `keynest.keyring.rotation.cron` (`KEYNEST_KEYRING_ROTATION_CRON`): six fields, seconds first, as in `0 0 4 1 1,7 *`. Startup refuses a five-field expression or one it cannot read, rather than guess what you meant. `-` turns scheduled rotation off; manual rotation still works.
- **It only rotates into a backed-up key.** A run rotates only when a confirmed backup holds the pending key, the same check as a manual rotation ([Confirming a backup](#confirming-a-backup)). Otherwise it changes nothing and logs a warning that says why, and does so again at every run until you back up and confirm. A scheduled run never uses the unbacked-rotation code.
- **What a run does** is what a manual rotation does: it writes the new keyring file atomically, removes stale one-time code files, then re-wraps every data key under the new active key while the API keeps serving, and retires the old key when every row has moved. Vault writes that create a data key during the run finish against the keyring they started with; the switch waits for them, for up to a minute, and vault reads and writes that need the keyring pause while it waits. If the wait runs out, the run fails and the current key stays active. A data key made just before the switch is moved by the same re-wrap.
- **After a run,** back the state directory up and confirm it, as after a manual rotation. Until you do, every later scheduled run is skipped with the warning above.
- **Missed runs are not made up.** If the API is stopped at the scheduled time, or the run is skipped, the next rotation is the next scheduled time: six months later with the default. Rotate by hand ([above](#rotating-the-master-key)) if you do not want to wait.
- **One job at a time.** Keynest's scheduled jobs share one thread, so a rotation never overlaps the legacy migration or the data key reseal, and other background jobs such as session cleanup wait until it finishes. If that thread pool is made larger, a run that finds the migration or reseal still busy after five minutes is skipped with a warning. A run whose keyring file could not be written is skipped too; the current master key then stays active. Shutdown waits up to two minutes for a running rotation before it clears the keyring from memory. If the re-wrap stops halfway, the new key is already active, the old one stays retiring, and the next start finishes the re-wrap.
- **A full keyring** (64 master keys) skips the run with a warning, as a manual request refuses.

Each run records a `KEYRING_ROTATION_SCHEDULED` security event: `SUCCESS` when it rotated, `REJECTED` when it was skipped for the backup or a full keyring, and `ERROR` when it was busy or failed ([Security events](../security/events.md)). Codes and keys are never logged. The schedule only runs where the keyring is on, so hosts without a persistent disk never rotate on their own.

## Rotating data keys

A data key rotation gives users new data keys and moves their items to them. Use it when one user's data key, or every user's, may have been exposed, for example through a memory dump of the running API. It does not change master keys, and it does not help against a leaked keyring file or state directory backup: use [the compromise procedure](#the-compromise-procedure) for that.

1. **Request.** Start with `keynest.keyring.rotate-data-keys=request` (`KEYNEST_KEYRING_ROTATE_DATA_KEYS=request`). `keynest.keyring.scope` (`KEYNEST_KEYRING_SCOPE`) chooses whose keys: `all` (or empty) for every user, or one user's ID (the UUID in `users.id`). The start writes `keyring/codes/rotate-data-keys.code`, with the scope on its `scope=` line. It refuses when no user in the scope has an active data key, and refuses a scope that is neither `all` nor a user ID.
2. **Rotate.** Start with `keynest.keyring.rotate-data-keys=<code>` and the **same** scope. The code was made for that scope: a code requested for one user does not rotate everyone's keys, and the other way round. Each active data key in the scope becomes **retiring** in one database transaction, before the keyring's operation counter moves, and the log says how many. Nothing else changes in that start, and the API starts as usual.
3. **Move the items.** From then on, a user's next write creates a new active data key. A background job, every `keynest.keyring.reseal.interval-millis` (default 30 seconds) and at most `keynest.vault.seal-migration.batch-size` items per batch, reseals every item whose envelope names a retiring data key with its owner's active key, creating one if needed. Each item is moved under its owner's lock, like an edit, so the two never overwrite each other. Progress is judged by the key ID inside each envelope, never by a column. When none of a user's items names a retiring key any more, the key is deleted from `user_data_keys` on the next pass, so that a read that loaded an item just before it moved can still open it. The log reports each pass that did something: how many items moved, how many keys were deleted, and how many could not be moved yet.
4. **Remove the settings**, and wait for the log line "Data key reseal: no retiring data key is left". It comes once, on the first pass that finds no retiring key after a pass that did work.

**An item that does not open** is counted in the log, never named, and keeps its retiring key in the database, so the item stays as it was; a later pass tries again. Restore that item from a matching database backup.

**Saved AI provider keys** ([ADR-0041](../architecture/decisions/ADR-0041-saved-ai-keys.md)) move the same way, and a retiring data key also stays while one of them uses it. A saved key that fails authentication under its data key can't be opened by anything any more, so it is deleted and counted in the log; its owner can save it again. What a **run token** covers ([ADR-0043](../architecture/decisions/ADR-0043-keynest-run.md)) moves and is deleted by the same rules.

**A data key that reaches its encryption limit** (2^28 items sealed) becomes retiring by itself, and the same background job moves its items and deletes it.

The request and the rotation log the scope, which for one user is that user's ID. Codes, keys and item contents are never logged.

**Backups.** Database backups taken before the rotation still hold the old data keys, wrapped under master keys that the keyring keeps, and in those backups the old keys are still **active**. After restoring such a backup, new writes use the old keys again: rotate the data keys again. A backup taken while the reseal was running holds retiring keys, and the background job moves those items again. If a data key was exposed, treat every database backup from before the rotation as holding it.

## The compromise procedure

Use it when a master key, the keyring file or a state directory backup may have leaked: a lost disk, a stolen server, or a backup copied somewhere it should not be. It is the only response that helps. A rotation activates the pending key, which every copy of the keyring file also holds, and a data key rotation leaves the master keys as they are.

1. **Request.** Start with `keynest.keyring.compromise=request` (`KEYNEST_KEYRING_COMPROMISE=request`). The start writes `keyring/codes/compromise.code` and stops. The procedure always covers every user, so `keynest.keyring.scope` is refused with it, and it runs alone, like every code action.
2. **Replace.** Start with `keynest.keyring.compromise=<code>`. No confirmed backup is needed. Before the API serves requests, this start:
   - moves every active data key to **retiring** and deletes every saved AI provider key and every run token, in one database transaction, before the keyring file changes;
   - marks the active, pending and retiring master keys **compromised** and moves them to retiring, and generates new active and pending keys. The old pending key is never used, because it may have leaked with the rest;
   - re-wraps every data key under the new active key, as a rotation does;
   - once every data key is under the new key and unwraps with it, retires the compromised keys and **removes their bytes from the keyring file at once**, with no retention period. Their IDs and dates stay.

   The log names the new active key and says how many master keys were marked and how many data keys are retiring, then how many compromised keys lost their bytes. If owners had saved AI provider keys, it also says how many were deleted. Tell those owners to **revoke those keys at the provider**: whoever has the leaked key and a copy of the database can read them, and Keynest can't revoke them. It says the same of run tokens. Owners make new ones, after changing the secrets the old ones covered, as for every item that may have been read.
3. **Back up now.** Back up the state directory and confirm it ([Confirming a backup](#confirming-a-backup)), and make a new [keyring backup](#keyring-backups). Every earlier state directory backup and keyring backup holds the compromised keys. The next scheduled rotation waits for this confirmation.
4. **Let the items move.** From then on, the background reseal moves every item to a new data key, as in [Rotating data keys](#rotating-data-keys). Wait for the log line "Data key reseal: no retiring data key is left".
5. **Remove the setting.** Left set, the code is refused at the next start.

**If something stops halfway.** If writing the keyring file fails after the database step, nothing else changed and the code still works: start again with it. The saved AI provider keys and run tokens are already deleted by then. If the start fails after the keyring file was written, for example because the database is unreachable during the re-wrap, the code no longer works: remove the setting, and the next plain start finishes the job. If a data key cannot be re-wrapped, the log counts it, and the compromised keys stay retiring, with their bytes, until a later start re-wraps every row; every start until then warns that compromised keys still hold their bytes. Restore that row from a matching database backup, or delete it, and the bytes go at that start. While a compromised key is still retiring, Keynest versions without the compromise procedure refuse the keyring file, and keyring backups made in that time, so finish the re-wrap before you roll back to one.

**What stays exposed.** The procedure protects what Keynest stores from now on, not copies made before it. Whoever has the leaked key can still read:
- **database backups taken before the procedure**, and the database itself as it was then, since its data keys are wrapped under the leaked key. Until the reseal finishes, live items are still sealed under those data keys; only copies of the database from before the procedure expose them;
- **state directory backups and keyring backups taken before the procedure**, which hold the compromised keys;
- **retired master keys that still have their bytes** within the retention period. The procedure leaves them, so older database backups stay restorable, and the log says how many there are. If they leaked, the data they protected in older database backups was exposed anyway. Set `keynest.keyring.retired-retention` to `0s` for one start to remove them ([Retired keys and retention](#retired-keys-and-retention));
- **items still sealed under the legacy key**, which stays in the keyring until the migration moves them and the legacy floor is raised ([Moving an upgraded installation](#moving-an-upgraded-installation-to-data-keys)). The log warns when the keyring still holds it;
- older disk blocks and file-system snapshots of the state directory.

Delete or lock away the copies you no longer need.

**Restoring an older database afterwards** needs a keyring backup from its own time, because the current keyring no longer has the compromised keys' bytes. That restore brings them back as retired keys with their bytes, and running the procedure again does not remove them, because it marks only keys in use. Once the restore start has re-wrapped the restored database under the active key, start once with `keynest.keyring.retired-retention=0s`: that removes the bytes of every retired master key that no data key names, the restored compromised keys among them. Then run the compromise procedure again, because the restored database's data keys were wrapped under the leaked keys.

Codes and keys are never logged.

## Keyring backups

`keynest.keyring.backup=<path>` writes a copy of the keyring file encrypted under a passphrase that you choose, then stops the start. The copy holds every master key, including the pending key the next rotation activates, so a backup taken since the last rotation covers the database after the next one too.

**The passphrase file.** Keynest reads the passphrase from the file that `KEYNEST_KEYRING_BACKUP_PASSPHRASE_FILE` names, never from the environment or the command line. The file must be UTF-8 text. The passphrase follows the account passphrase rules: at least 15 characters, at most 1,024 UTF-16 code units, not only spaces. One line break at the end of the file is removed, since most editors add one; nothing else is trimmed, so a space at either end is part of the passphrase. Keep the passphrase offline and apart from the backup file: anyone who has both can read the vault.

**Writing a backup.**

1. Stop the API: the state directory allows one instance at a time.
2. Start once, with the keyring on, with `keynest.keyring.backup=<path>` and the passphrase file. The path must be absolute, its directory must exist, and it must not be inside the state directory. Keynest never replaces a file: an existing path refuses.
3. The start writes the file with mode `0600`, reads it back and opens it with the passphrase, logs the path and the number of master keys, then stops with a message that says so. A backup that cannot be read back is never reported as written.
4. Remove the setting, **delete the passphrase file**, and start the API as usual. A backup setting left in place refuses every later start, because the file now exists.
5. Confirm the backup ([Confirming a backup](#confirming-a-backup)), so the next rotation knows a backup holds its key.

The backup is encrypted with Argon2id (64 MiB of memory, 3 passes, 4 lanes) and the same envelope as vault items. A backup file never opens as a keyring file, or the reverse.

**With Docker**, the API runs as uid 10001 inside the container. Give it a host directory for the backup and one for the passphrase, both readable by that user, and pass the settings with `-e` so your `.env` file never holds them:

```sh
mkdir -p ./keyring-backups ./keyring-passphrase
chmod 700 ./keyring-backups ./keyring-passphrase
# Write the passphrase into ./keyring-passphrase/passphrase with an editor, then:
chmod 600 ./keyring-passphrase/passphrase
sudo chown -R 10001 ./keyring-backups ./keyring-passphrase
docker compose stop manager-api
docker compose run --rm \
  -v "$PWD/keyring-backups:/backups" -v "$PWD/keyring-passphrase:/passphrase:ro" \
  -e KEYNEST_KEYRING_BACKUP=/backups/keyring-2026-12-11.knbackup \
  -e KEYNEST_KEYRING_BACKUP_PASSPHRASE_FILE=/passphrase/passphrase \
  manager-api
sudo rm -rf ./keyring-passphrase
docker compose up -d manager-api
```

Then move the backup file off the host, to storage apart from database backups.

## Restoring a keyring backup

A restore brings back master keys after the keyring file was lost, or adds back keys that an older database backup needs. It runs before the keyring is opened, so it works with no keyring file at all. It is a one-time code action ([One-time codes](#one-time-codes)):

1. Stop the API.
2. **Request.** Start once with `keynest.keyring.restore=request`, `keynest.keyring.restore-from=<backup file>` and the passphrase file. The start opens the backup, works out the restored keyring, logs counts only (keys added, keys already present, removed key bytes restored, whether a rotation is completed, keys still missing), writes `keyring/codes/restore.code` and stops. Nothing else changes.
3. **Restore.** Start once with `keynest.keyring.restore=<code>` and the same backup file and passphrase file. The start does the same work again, refuses on any difference, writes the restored keyring atomically, and continues as a normal start.
4. Remove the three settings, delete the passphrase file, and **write a new keyring backup** right away: the restored keyring has a new pending key or a new epoch that no earlier backup holds.

**What the restore keeps.**

- **No keyring file:** the backup's keys are used. If stored data keys already use the backup's pending key, a rotation happened after the backup: the restore completes it, as a rotation would, and clears the backup confirmation so the next rotation waits for a fresh backup.
- **A keyring file exists:** its active and pending keys stay. If stored data keys already use its pending key, the file is older than the database, for example a state directory copy put back after a rotation: the restore refuses and asks you to move the file out of the state directory and restore from the backup alone. Keys only the backup has join as retired. A retired key whose bytes were removed after retention gets them back, keeping its state and retirement date. A key in both files with different bytes refuses the restore: one of the files is damaged or from another installation.
- Every restore gives the keyring a new epoch, so every code made before it, including one left in the configuration, stops working.

**Refusals.**

- A wrong passphrase and a damaged backup file give the same message. Neither says which.
- If stored data still names a master key that neither file has, the restore refuses and says a newer keyring backup is needed. Nothing is written.
- If the current keyring file is damaged, the restore refuses: move the file out of the state directory, then restore from the backup alone.
- The usual startup checks apply to the restored keyring, so a backup holding the demo key is refused under the `prod` profile, and a different `KEYNEST_VAULT_KEY_HEX` is refused as at any start.
- A restore code stops matching when the backup file, the keyring file or the stored data keys change between the request and the restore. Request a new one.

**Restoring a database backup** follows ADR-0026 part 5: lower the legacy floor if the backup has items under the legacy key, restore the database, and restore a keyring backup only if startup reports a missing master key. Every start re-wraps restored data keys under the active master key.

## Unlock at startup

By default the keyring file is protected only by its permissions, so anyone who can read the state directory, or a backup of it, can read the vault. Unlock at startup (`keynest.keyring.unlock=passphrase`) encrypts the file under a key derived from an **unlock secret** that you keep somewhere else. The file at rest, and every state directory backup taken in this mode, is then useless without the secret.

**What it costs.** Every start needs the secret, and **losing the secret loses the vault**: no code, backup or support step can open the file without it. Keep a copy of the secret apart from the state directory and its backups, for example in your password manager or a sealed envelope. Keyring backups (`keynest.keyring.backup`) are separate: they use their own backup passphrase, so a keyring backup still opens if the unlock secret is lost.

**The secret** follows the same rules as the backup passphrase (ADR-0012): UTF-8 text of at least 15 characters and at most 1,024 UTF-16 code units, not only whitespace. One line break at the end of the file is ignored. 64 hex characters from a random generator also work, for example `openssl rand -hex 32 > unlock-secret`. Keynest reads it once at startup, derives the key with Argon2id (64 MiB, 3 passes, 4 lanes; this takes a moment and needs that memory) and clears it from memory on a best-effort basis. Neither the secret nor its length is ever logged.

**Where the secret comes from.** Set `KEYNEST_KEYRING_UNLOCK_FILE` to a file that holds it, such as a Docker or Kubernetes secret mounted read-only. **Do not keep that file on the same disk as the state directory or in its backups**, or the lock protects nothing. Without the setting, a start from an interactive terminal asks for the secret without echoing it; a start without a terminal (a container, a service) refuses with a message that names the setting.

**A new installation** can start locked: set `keynest.keyring.unlock=passphrase` and the unlock file before its first start, and the keyring file is created in unlock mode.

**Locking an existing keyring, changing the secret, unlocking** are one code action, `unlock-change` ([One-time codes](#one-time-codes)). Its target is unlock mode with the secret in `KEYNEST_KEYRING_NEW_UNLOCK_FILE` when that is set, and the default mode otherwise. Each start reads the keyring with the **current** settings:

| You want to | Current settings | Add for both starts |
| --- | --- | --- |
| Lock a keyring in the default mode | (none) | `KEYNEST_KEYRING_UNLOCK_CHANGE`, `KEYNEST_KEYRING_NEW_UNLOCK_FILE` |
| Change the secret | `KEYNEST_KEYRING_UNLOCK=passphrase`, `KEYNEST_KEYRING_UNLOCK_FILE` (old secret) | `KEYNEST_KEYRING_UNLOCK_CHANGE`, `KEYNEST_KEYRING_NEW_UNLOCK_FILE` (new secret) |
| Go back to the default mode | `KEYNEST_KEYRING_UNLOCK=passphrase`, `KEYNEST_KEYRING_UNLOCK_FILE` | `KEYNEST_KEYRING_UNLOCK_CHANGE` |

With Docker, after `docker compose stop manager-api`, the change looks like this (here, locking, with the new secret in `./new-unlock`, readable by the API's user, uid 10001):

```sh
docker compose run --rm -v "$PWD/new-unlock:/run/secrets/new-unlock:ro" -e KEYNEST_KEYRING_UNLOCK_CHANGE=request -e KEYNEST_KEYRING_NEW_UNLOCK_FILE=/run/secrets/new-unlock manager-api
docker compose run --rm --no-deps --entrypoint cat manager-api /var/lib/keynest/state/keyring/codes/unlock-change.code
docker compose run --rm -v "$PWD/new-unlock:/run/secrets/new-unlock:ro" -e KEYNEST_KEYRING_UNLOCK_CHANGE=<code> -e KEYNEST_KEYRING_NEW_UNLOCK_FILE=/run/secrets/new-unlock manager-api
```

For the usual starts afterwards, mount the secret file the same way and set `KEYNEST_KEYRING_UNLOCK_FILE` to its path in the container.

The start with the code rewrites the keyring file atomically in the target mode, with a new salt, checks that it opens with the key derived from the new secret, and **stops** with a message that lists the settings for the next start. Then:

1. remove `KEYNEST_KEYRING_UNLOCK_CHANGE` and `KEYNEST_KEYRING_NEW_UNLOCK_FILE`;
2. set `KEYNEST_KEYRING_UNLOCK=passphrase` with `KEYNEST_KEYRING_UNLOCK_FILE` naming the new secret's file, or `KEYNEST_KEYRING_UNLOCK=none` without an unlock file after going back to the default mode;
3. **back up the state directory again**, and confirm the backup ([Confirming a backup](#confirming-a-backup)).

The change gives the keyring a new epoch, so every earlier code stops working. **Older state directory backups stay in the old mode**, under the old secret: keep the old secret as long as you keep those backups, or delete them. A keyring left in the old mode is refused with a message that names the setting to change; Keynest never converts a file on its own.

**Refusals.** A wrong secret and a damaged file give the same message (`the unlock secret is wrong or the keyring file is damaged`), because GCM cannot tell them apart; try the secret again from your copy before you treat the file as damaged, and restore the state directory or a keyring backup only then. Key derivation parameters below the floor in a file are refused before any derivation.

**Running in unlock mode.** A scheduled or manual rotation, the compromise procedure and a restore write the new file in unlock mode, with the key derived at startup, so they need no second copy of the secret. Code files in `keyring/codes/` and the rollback anchor's logs are not encrypted by the unlock secret; codes are short-lived and anchor logs hold no key material.

**Hosts without a terminal or a secret store**, such as the Render test deployment, keep the default mode.

## Retired keys and retention

A retired master key stays in the keyring file for `keynest.keyring.retired-retention` (default `365d`, owner-confirmed), so an older database backup can still be restored. After that, Keynest removes the key's bytes from the current file at the next start, keeping its ID and dates. It never removes them while a stored data key still names the key or, with the rollback anchor on, while an anchor log does. The log says how many keys lost their bytes.

- `0s` removes the bytes of retired keys at the next start. A value shorter than the default is logged as a warning at every start, and a negative value refuses startup.
- Removal does not reach older disk blocks, file-system snapshots or earlier state directory backups.
- A database backup older than the retention period needs a state directory backup from its own time: startup refuses rows wrapped under a master key whose bytes are gone.

Only keyring master keys (IDs starting `mk:`) lose their bytes here. The legacy key is never retired by this step, and would keep its bytes even if it were: its removal after the migration comes later.

## The rotation drill

ADR-0026 part 6 asks every operator to rehearse a rotation and its rollback on a disposable installation before relying on it, and CI runs the same drill on every change (`KeyringRotationDrillTest`). Use a copy of your setup with synthetic data, never the production installation. Each step is a start of the API with the settings named; keep the passphrase file and the backups outside the state directory.

1. **Create.** Start a new installation with the keyring on and no `KEYNEST_VAULT_KEY_HEX`. Create two users with a few items each and note their secrets.
2. **Back up the database** with your usual tool (`pg_dump`, or `SCRIPT TO` for H2).
3. **Back up the keyring** with `KEYNEST_KEYRING_BACKUP` and `KEYNEST_KEYRING_BACKUP_PASSPHRASE_FILE` ([Keyring backups](#keyring-backups)), then [confirm the backup](#confirming-a-backup) with `KEYNEST_KEYRING_BACKUP_CONFIRMED=request` and then its code.
4. **Rotate** with `KEYNEST_KEYRING_ROTATE=request` and then its code ([Rotating the master key](#rotating-the-master-key)). Because the backup from step 3 holds the pending key, no unbacked-rotation code is asked for. Every item still opens, every data key is now wrapped under the new active master key, and the old one is retired with its bytes kept.
5. **Use it.** Create one more item, and check that every item opens. Then [rotate one user's data keys](#rotating-data-keys) with `KEYNEST_KEYRING_ROTATE_DATA_KEYS=request`, `KEYNEST_KEYRING_SCOPE=<user ID>` and then the code with the same scope. Wait for the reseal pass in the log, and check that every item opens and that the user's old data key is gone from `user_data_keys`.
6. **Roll back the database** to the backup from step 2. The item from step 5 is gone, as expected.
7. **Re-anchor**: the rollback anchor, on by default, refuses the start with mostly `older` and `missing` rows. Confirm them with the code ([The rollback anchor](#the-rollback-anchor)). With the anchor switched off, skip this step.
8. **Start again.** Every item from step 1 opens: the start re-wraps the restored data keys under the active master key.

**Rollback variants.** Rehearse both:
- **Merge.** Before step 6, start once with `KEYNEST_KEYRING_RETIRED_RETENTION=0s` so the retired key loses its bytes. After restoring the database, startup refuses: the database names a master key without bytes. [Restore the keyring backup](#restoring-a-keyring-backup) from step 3 (`KEYNEST_KEYRING_RESTORE=request`, then the code). The restore merges it into the newer file: the old key gets its bytes back, the active key stays the same, and every item opens.
- **Lost keyring.** After step 4, delete `keyring/keyring.v1`. Startup refuses because data keys exist without a keyring file. Restore the keyring backup from step 3. Because the backup holds the key that step 4 made active, the restore completes the rotation from it, and its log line says so. Every item opens. Then restore the database backup from step 2 as well: every item still opens, because the retired key kept its bytes.

**Upgrade drill.** This is also the rollback anchor's rehearsal (ADR-0025). Start a disposable installation with the keyring off and an environment key, create items in Seal v1 and v2, and back up the database. Start it with the keyring and the anchor at their defaults: the first start refuses with `unknown` rows of `users without a log`, so confirm the first anchor with its code ([Upgrading an installation that has items](#upgrading-an-installation-that-has-items)). Then follow [Moving an upgraded installation](#moving-an-upgraded-installation-to-data-keys) to the legacy floor. Restore the database backup: startup refuses with the count of items under the legacy key. Lower the floors: the anchor now refuses with `older` rows, so confirm them with the new code. Migrate again and raise the floors, and every item opens with no further code.

At no step does the log show a key, a code, a passphrase or a secret.

## The rollback anchor

[ADR-0025](../architecture/decisions/ADR-0025-vault-rollback-detection.md) adds a rollback anchor: one log per user in the state directory, `anchor/users/<user ID>.log`, that records the generation, envelope digest and details digest of each of that user's items. Its records are chained with HMAC-SHA-256 under a key derived from the keyring's master key. It is **on by default** whenever the keyring is on. It records every vault write, compares every row with the anchor at startup, checks every read, takes the first anchor of an installation that already has items with a one-time code, compacts the logs on a schedule, and re-signs them when the master key rotates.

It protects against a database-only rollback: someone who can change or restore the database, but not the state directory, putting an item back to an older password or details, or adding, changing or removing items behind the API. The API then refuses those rows at startup and at read instead of serving them. It does not notice the database and the state directory rolled back together, so store state directory backups apart from database backups. Item AAD v2 and a check in Manager Web follow in a second slice.

**New installations** need nothing: the anchor starts at once, and each user gets a log at their first write.

### Upgrading an installation that has items

On the first start of this version, an installation with the keyring on and vault items has no anchor yet, so it refuses with `unknown` rows of `users without a log` and writes a one-time code to the state directory. Start once with that code, as [Confirming with a one-time code](#confirming-with-a-one-time-code) says: that start creates the first anchor from the database as it is then. Do it right after a normal shutdown of the previous version, when you know the database is the one you have been running. The Compose files pass `KEYNEST_VAULT_ANCHOR_REANCHOR` through for that start: put it in the environment file, start with `up -d --wait`, wait until the API is ready (its `/actuator/health/readiness` answers, or the log says `Rollback anchor re-anchored`), then remove it and run `up -d` again. An installation that already ran with `keynest.vault.anchor.enabled=true` has its anchor and starts as before.

An installation that upgrades from the keyring off (the environment key) refuses the same way at its first start with the keyring on; confirm the anchor first, then [move it to data keys](#moving-an-upgraded-installation-to-data-keys). The [upgrade drill](#the-rotation-drill) rehearses the whole path.

### Turning it off

Set `keynest.vault.anchor.enabled=false` (`KEYNEST_VAULT_ANCHOR_ENABLED=false`) to defer it, for example until you have had time to confirm the first anchor. The startup log then warns that rollback detection is off. While it is off:
- a database-only rollback of an item, or a change made directly in the database, is served without a warning, as before this version;
- writes are not recorded, so turning it on again refuses startup until you confirm the changes made in the meantime with a code ([Once on, leave it on](#once-on-leave-it-on));
- a keyring rotation leaves the logs as they are ([Keyring rotation and compromise](#keyring-rotation-and-compromise)).

With the keyring off the anchor is off too, the startup log says that rollback detection is off, and setting it to `true` refuses startup. Leave the setting empty, as the Compose files do, to follow the keyring.

### Confirming with a one-time code

Whenever a start finds rows that the anchor cannot vouch for, it refuses, logs the counts below and writes a code to `anchor/codes/reanchor.code` in the state directory (mode `0600` in a `0700` directory, replaced at each refused start). The code is never written to the log; the log names only the file. To accept the database as it is now as the truth:
1. Read the counts in the refusal and make sure they are what you expect: after a first start, `unknown` rows of `users without a log`; after a deliberate database restore, mostly `older` and `missing` rows.
2. Stop the API, so that a restart policy does not keep starting it (`docker compose stop manager-api`), and read the code from the file, for example with `docker compose run --rm --no-deps --entrypoint cat manager-api /var/lib/keynest/state/anchor/codes/reanchor.code`.
3. Start once with `keynest.vault.anchor.reanchor=<code>` (`KEYNEST_VAULT_ANCHOR_REANCHOR`). The start compares everything again; if the same rows still differ in the same way, it replaces each affected user's log with a snapshot of their rows, logs the counts again, records a `VAULT_ANCHOR_REANCHOR` security event with counts only, deletes the code file and continues. Users with nothing to accept keep their logs as they are.
4. Wait until that start is ready (its `/actuator/health/readiness` answers, or the log says `Rollback anchor re-anchored`); `up -d --wait` alone returns before that. Then remove the setting and recreate the container without it (`docker compose up -d`): a restart that still has the code refuses, because nothing is left to accept.

The start refuses instead when the code does not match what differs now, for example because the database changed after the code was written; it then writes the code for what differs now to the same file (the same code again if nothing changed). It also refuses when the setting is set but nothing differs, so a code left in an environment file cannot switch detection off. While the anchor is off, the setting is ignored with a warning. The code is derived from the active master key and the exact differences, so a person who can change the database but not read the state directory cannot produce one.

A log whose records fail their integrity check, or that is malformed, still refuses startup without a code: the code accepts the database, not a damaged log. A log that names a master key the keyring lacks cannot be checked at all, so it counts as unverifiable and gets a code like a missing log. Move that log aside only after you have found out what changed it; its user then counts as having no log, and the next refused start issues a code.

### What changes for vault writes

Every write that changes an item (create, update, delete, native restore and the reseals) first records the item's new state in the owner's log, then commits, then records the outcome. Writes take one process-wide lock while they record, so they no longer overlap.
- If the anchor cannot record a write before its commit, the write is refused and nothing changes. The API answers `503` with `VAULT_ANCHOR_UNAVAILABLE`.
- If the write committed but its outcome could not be recorded, the API answers `503` with `VAULT_WRITE_UNCERTAIN`, and Manager Web says the change may have been saved. The API keeps the new state and records it with that user's next write. A restore reports this as `RESTORE_FAILED`, which Manager Web already shows as "may have finished".
- After a crash, each item with an unrecorded outcome is resolved at the next start against its committed row: the new state is recorded as committed, the old state (or no row, for a new item) as rolled back. A row that matches neither refuses startup with a code, or refuses that user's writes when found while running.

### Startup compares every row

A start with the anchor on refuses, with counts only and a one-time code (above), when a row differs from its owner's log: an item created, changed or deleted behind the anchor, a row put back from an older copy, or a row that matches neither state of a write a crash interrupted. The message gives one count for each kind of difference, then the users whose items have no log and the logs the keyring cannot verify, for example `older=1, newer=0, changed=0, unknown=0, missing=0; users without a log=0, unverifiable logs=0`:
- `older`: the row has an earlier generation than the log, as when a row is put back from an older copy.
- `newer`: the row has a later generation than the log.
- `changed`: the row has the log's generation but a different envelope or details.
- `unknown`: the log has no record of the item.
- `missing`: the log has the item but the database has no row.

### Reads are checked too

While the API runs, every read of an item is compared with its owner's log: reveal, view, export, restore's comparison with existing items, the duplicate check, and the details shown in the vault list, search and Overview. A row that differs is never served or changed:
- Revealing, viewing, updating or deleting it answers `409` with `VAULT_ITEM_UNAVAILABLE`, and Manager Web says the item doesn't match the vault's records.
- Lists keep the item and show it as unavailable, with no details. Search and Overview also report `missingItems`, the count of items the log has but the database lacks, and Manager Web says how many are missing. Search and Overview read only an item's generation and details, so a row whose encrypted password alone was changed still shows there as normal; revealing or opening it is refused.
- An export, a restore or the duplicate check when creating an item that meets such a row is refused as a whole (`503 EXPORT_DATA_UNAVAILABLE`, `RESTORE_FAILED`, `409 VAULT_ITEM_UNAVAILABLE`); an export of everything leaves out items that are in the log but have no row. The Seal migration and the reseals leave the item as it is and try it again in a later pass.
- Each difference is logged once per item and kind as a security event, `action=VAULT_ANCHOR_MISMATCH outcome=REJECTED item_id=<item ID> mismatch=<kind>`, with the kinds above. The event names no user, label or secret.
- Before refusing, the API reads the row again under the writer lock, so a read that only saw an older snapshot during a write is not a difference. Only one of the last few states the API itself replaced for that item in the last minute counts as an older snapshot; any other row is a difference, even if the right row is back by the time the API looks again. If the lock is not free within 30 seconds, the read is refused and nothing is reported: a single item or a list answers `503 VAULT_ANCHOR_UNAVAILABLE`, an export or restore answers with its usual failure. Each such second read needs a second database connection while the first is held, so a burst of differing rows can use up the connection pool for up to 30 seconds.

Expiry reminders read the database directly and are not checked: a reminder may still name an item that differs from the log. Counts in Overview's totals and expiry filters include unavailable items.

### Compaction

Logs only grow: every write adds records. Each night at 03:30 server time (`keynest.vault.anchor.compaction.cron`), every log with at least 1000 records after its last snapshot (`keynest.vault.anchor.compaction.min-records`) is replaced by one snapshot of the same anchor, written atomically, with its numbering continued. Recording never waits for it. The run takes the writer lock one user at a time, so a vault write may pause briefly; a user whose lock stays taken for 30 seconds is left for the next run. It never runs at the same time as a master key rotation, the keyring or Seal migration, or the data key reseal: it waits up to five minutes for one to finish and otherwise skips the run. A write whose `commit` record failed is recorded in the snapshot, and records of writes still in progress are kept. A run missed while the API was down is not made up. Each run records a `VAULT_ANCHOR_COMPACTION` security event with counts only; startup refuses a 5-field or unreadable schedule and a threshold below 1.

### Once on, leave it on

Writes made while the anchor is off are not recorded, so switching it off, saving, and switching it on again refuses startup until you confirm the changes with a code. To go back, set it to `false` and leave it there.

### Restoring a database backup

Restoring the database rolls rows back, which is exactly what the anchor refuses, so the start after a restore refuses with mostly `older` and `missing` rows. Once you have checked that the restore was deliberate, confirm it with the code. The whole procedure, in order (ADR-0025 §4, ADR-0026 §5):
1. Stop the API, and lower the floors you raised (`keynest.keyring.legacy-floor=allow`, then `keynest.vault.aad-floor=v1`, then `keynest.vault.seal-floor=v1`), since the backup may hold rows from before a migration. Also set `keynest.vault.automatic-floors=false`, which ignores the floors Manager raised and recorded.
2. Restore the database.
3. Restore a [keyring backup](#restoring-a-keyring-backup) only if startup reports a missing master key.
4. Start: the start re-wraps restored data keys under the active master key, and the anchor refuses with a code.
5. Start once with that code to re-anchor.
6. Run the [migration](#moving-an-upgraded-installation-to-data-keys) again for rows from before it.
7. Raise the floors again, in order, or remove `keynest.vault.automatic-floors=false` and restart: the recorded floors apply again.

Restoring the state directory from an older file backup does the opposite: the logs go back and the rows look `newer`; confirm it the same way only if you restored it on purpose. Recreating or emptying the database while keeping the state directory refuses with `missing` rows: confirm it with the code if you meant to start over.

### Keyring rotation and compromise

Each log names the master key its records are signed under. When a rotation (by code or scheduled) or the compromise procedure makes a new key active, every log that names another key is rewritten as one snapshot under the new key, and the log says how many. A retiring master key is not retired, and no master key loses its bytes, while a log still names it; if a log cannot be re-signed, the log says so and the key stays retiring until a later start or rotation re-signs it. A log whose first record cannot be read, or that has group or other permissions, stops the start before any key changes; fix or move it aside first. A restore of a keyring backup logs how many logs name a master key the restored keyring has no bytes for.

Re-signing keeps each log's records as they are. After a suspected leak, a person who had the leaked key could also have written records that pass its checks, and the compromise procedure carries them over under the new key. If you suspect the state directory itself was changed, also check the database against a backup you trust and re-anchor from it.

This works only while the anchor is on. With it off, logs are left as they are, so if a retired key then loses its bytes and you turn the anchor back on, its logs are unverifiable and startup refuses with a code. Confirming it rebuilds those logs from the database as it is, which also accepts any change made to those users' rows; do it only when you know the database was not changed.

### Clients

`VAULT_WRITE_UNCERTAIN` means the write may already be saved, so clients must not retry on it: they read the vault again first.

Each log holds one record per write until a scheduled run compacts it. Back up the state directory together with the keyring, as for any other state there.

## Hosts without a persistent disk

Some free container hosts, Render's free tier among them, start each deploy on a fresh file system. A keyring file there would be lost at the next restart, together with the only copy of the master keys. On such hosts set `KEYNEST_KEYRING_ENABLED=false` together with `KEYNEST_VAULT_KEY_HEX` and `KEYNEST_VAULT_KEY_ID`; the [private test deployment](test-deployment.md) does. The rollback anchor is then off as well.

**Set it before you upgrade.** The keyring is on by default. A host that starts the new version without the setting creates a keyring file that the next restart loses. On a new installation, or one whose items have all moved to data keys, the first saved item creates a data key, and every later start then refuses, because data keys exist without the keyring file. (An upgraded installation that still has items under the environment key, with the migration off, keeps writing with that key, so it only re-imports it at the next start.) If startup refuses, set `KEYNEST_KEYRING_ENABLED=false` and restore the database from before the upgrade: items saved under the lost keyring cannot be opened again.
