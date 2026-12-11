# Keyring and the Keynest state directory (ADR-0026)

[ADR-0026](../architecture/decisions/ADR-0026-keyring-and-rotation.md) moves the vault key out of the environment and into a keyring file. The keyring will later hold the master keys that wrap each user's own data key. This page covers what exists today: the state directory, the keyring file, the import of the current environment key, per-user data keys and the migration of existing items to them.

**Status.** The keyring is being built in steps, and it stays **off by default** until the last step. With the keyring off, nothing on this page applies and the API works exactly as before. Turn it on only to try it on a disposable installation. Rotation, the keyring backup and the rotation drill come in the next steps, and this page grows with them.

| Setting (Docker environment variable) | Default | Effect |
| --- | --- | --- |
| `keynest.keyring.enabled` (`KEYNEST_KEYRING_ENABLED`) | `false` | Keeps the vault key in a keyring file in the state directory. |
| `keynest.state-dir` (`KEYNEST_STATE_DIR`) | see below | The Keynest state directory. |
| `keynest.keyring.cache.max-entries` (`KEYNEST_KEYRING_CACHE_MAX_ENTRIES`) | `1024` | The most unwrapped data keys kept in memory. |
| `keynest.keyring.cache.idle-timeout` (`KEYNEST_KEYRING_CACHE_IDLE_TIMEOUT`) | `10m` | How long an unused data key stays in memory. |
| `keynest.keyring.migration.enabled` (`KEYNEST_KEYRING_MIGRATION_ENABLED`) | `false` | Moves an upgraded installation's items to per-user data keys (below). |
| `keynest.keyring.legacy-floor` (`KEYNEST_KEYRING_LEGACY_FLOOR`) | `allow` | `refuse` stops reading the legacy key, after the migration (below). |

## The state directory

The state directory is Keynest's one location for security state that must not live in the database ([ADR-0025 part 2](../architecture/decisions/ADR-0025-vault-rollback-detection.md), accepted through ADR-0026). It is only opened while the keyring is on.

**Where it is.**
- **Docker:** `/var/lib/keynest/state`. The API image creates it owned by its user (uid 10001) with mode `0700`, and sets `KEYNEST_STATE_DIR`. Both Compose files mount the named volume `keynest_state` there. It is separate from the database volume, so a database backup never contains it.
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

**How files are written.** Every file is replaced atomically: Keynest writes a temporary file, syncs it, renames it over the old one and syncs the directory. Files have mode `0600`, subdirectories `0700`. Nothing in the directory is ever logged.

## The keyring file

The keyring lives in `keyring/keyring.v1` inside the state directory. It holds:
- an active master key and a pending master key (the key the next rotation will use);
- the imported environment key, as the **legacy** key, with its existing key ID, when there was one to import;
- a random epoch, an operation counter and the date of the last confirmed backup.

A SHA-256 checksum detects damage. A file with a bad checksum, an unknown format or broken keyring rules stops startup, and Keynest never regenerates it. In the default mode the file is protected by its permissions only. The opt-in unlock with a secret comes in a later step.

**It is a secret.** Anyone who can read the keyring file can read the vault, like anyone who has `KEYNEST_VAULT_KEY_HEX` today. Keep the state directory on a persistent volume and back it up separately from the database. Until the keyring backup command exists, back the directory up while the API is stopped, keep the copy encrypted, and keep it apart from database backups.

## Turning it on

**First start.** With the keyring on and no keyring file:
1. If per-user data keys exist (below), startup refuses, **even with `KEYNEST_VAULT_KEY_HEX` set**: only the lost keyring's master keys can open those items. Restore the keyring backup. Keynest never writes a new keyring in this case.
2. If vault items exist and `KEYNEST_VAULT_KEY_HEX` is not set, startup refuses: without the key, the items could never be opened. Restore the keyring file, or set the key.
3. Keynest creates the keyring and logs the file's path with a reminder to keep it on a persistent volume and back it up. If `KEYNEST_VAULT_KEY_HEX` is set, it is imported with `KEYNEST_VAULT_KEY_ID` as the legacy key. A new installation does not need it: its keyring then holds master keys only.

The key ID must not start with `mk:` or `dk:`, which the keyring reserves, and must be 1 to 255 UTF-8 bytes without NUL. The documented demo key is imported with a demo mark. The `prod` and `production` profiles refuse a keyring that holds a demo-marked key, and so does any configuration that forbids the demo key (`keynest.vault.allow-demo-key=false`; the Docker profile sets it from `KEYNEST_ALLOW_DEMO_VAULT_KEY`, which defaults to `false`), even after the environment key is removed. Keynest refuses such a key before it writes any keyring file.

**Later starts.** The keyring copy of the key is the one used.
- If `KEYNEST_VAULT_KEY_HEX` is still set, it and `KEYNEST_VAULT_KEY_ID` must match the legacy key exactly, or startup refuses. A changed environment key is therefore never used by mistake. The message does not say which value differs and never shows either one.
- You may remove `KEYNEST_VAULT_KEY_HEX` once you have a backup of the state directory. Startup then logs that the legacy key comes from the keyring. In this step, keep an offline copy of the key's hex value anyway: turning the keyring off, or going back to a Keynest version without it, needs the key in the environment again, and Keynest has no command yet that exports it from the keyring file.

**Turning it off again** is refused once per-user data keys exist (a row in `user_data_keys` or an item sealed with one): those items open only with the keyring. Until then, an upgraded installation can still turn it off; set the key back in the environment first.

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

An upgraded installation moves its stored items from the legacy key to per-user data keys in three steps. Each step is a configuration change and a restart; back up the database and the state directory before you start.

1. **Migrate.** Set `keynest.keyring.migration.enabled=true` (`KEYNEST_KEYRING_MIGRATION_ENABLED=true`) together with `keynest.vault.seal-format=v2`. Startup refuses the migration without the keyring on or with the v1 writer. From that start, every new or changed item uses its owner's data key, and the [Seal migration](seal-format.md) runs in the background, with its batch size and interval settings. Each row goes to one target in one step: Seal v2, item AAD v1 and its owner's data key. Rows are never moved back, the pass resumes after a restart from the rows themselves, and a user's edit and the migration of the same row never overwrite each other (both take the owner's lock). When no row is left, the log says "Keyring migration complete" and names the next two settings.
2. **Raise the Seal floor.** Set `keynest.vault.seal-floor=v2`, as in the [Seal rollout](seal-format.md#rollout). Startup refuses it while any row still needs the Seal migration.
3. **Raise the legacy floor.** Set `keynest.keyring.legacy-floor=refuse` (`KEYNEST_KEYRING_LEGACY_FLOOR=refuse`). Startup refuses it without the Seal floor at v2, and while any stored item still uses the legacy key, with their count. From then on:
   - the legacy key is no longer used: it is not given to the vault, and any read of an item under it is refused with a fixed message. Its bytes stay in the keyring file, and in memory with the rest of the file, until a later step removes them after a retention period;
   - `KEYNEST_VAULT_KEY_HEX` and `KEYNEST_VAULT_KEY_ID` are not read, so you can remove them; a value left there is ignored and never compared. The hosted Compose file still asks for both until the last step of the slice, so keep them there for now;
   - an item put back under the legacy key, for example by restoring an older database backup, stops startup until you lower the floor and migrate again. A migration start also finds rows recorded as on a data key whose envelope uses the legacy key, logs their count and moves them. A row that does not open is counted in the log, stays where it is and keeps the floor refused: restore it from a matching backup.

Once data keys are in use, the [Seal migration](seal-format.md) (`keynest.vault.seal-migration.enabled`) also moves rows to data keys, since new items already use them. You can leave `keynest.keyring.migration.enabled` on after step 1; with nothing left to move, a pass visits no rows. The legacy key stays in the keyring file for now: removing it after a retention period is a later step.

**Going back.** Lowering `keynest.keyring.legacy-floor` to `allow` loads the legacy key again from the keyring. Turning the migration off does not move items back: items already on data keys stay there, and new items keep using data keys.

**Backups.** A database backup now holds the wrapped data keys, and only the keyring file can unwrap them. Keep both backups, separately: either one alone cannot open the vault, and losing the keyring file loses every item sealed with a data key.

## Hosts without a persistent disk

Some free container hosts, Render's free tier among them, start each deploy on a fresh file system. A keyring file there would be lost at the next restart, together with the only copy of the master keys. Keep `KEYNEST_KEYRING_ENABLED=false` on such hosts; the [private test deployment](test-deployment.md) does.
