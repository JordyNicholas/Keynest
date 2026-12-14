# ADR 0026 — Keyring, per-user data keys and rotation

## Status

**Accepted** — December 11, 2026 (America/Sao_Paulo), #456, owner decision D18 ([roadmap §7](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions)). Proposed on December 7, 2026. Acceptance fixes the design below; it is not evidence of implementation. Implementation goes through focused major PRs (M-b, plus M-c and M-d where they apply) that each carry the evidence listed below, and each needs the owner's yes before it merges (D17).

**Implementation.** The first slice is merged (owner decision D19): data key wrapping vectors (#488), the state directory and keyring file (#489), per-user data keys (#490), the migration from the server-wide key (#491), manual master key rotation with one-time codes and retention (#492), keyring backup and restore (#493), and the keyring on by default with the rotation drill in CI (#494). The second slice (owner decision D21) builds the parts that do not wait for ADR-0025, one focused PR each: data key rotation by code with the background reseal (#500), then scheduled rotation and its backup gate (#503), the compromise procedure (#504), and unlock at startup (this PR). The anchor parts landed with ADR-0025's first slice (ADR-0025 part 6): re-signing during rotation, the retirement check on logs, step 7 of the drill and the anchor counts in a restore; the drill's upgrade variant is also ADR-0025's rehearsal, now that the anchor is on by default. The required evidence below is met for the first slice, for data key rotation by code, for scheduled rotation, for the compromise procedure, for unlock at startup and for the anchor steps.

**Owner decision, December 11, 2026 (D18).** Asked whether to record this ADR as accepted, with the keyring's one-time codes in the API log and the keyring off on the Render test deployment, the owner answered: "You should. I'm just worried that if the keyring's one-time codes appear in the API logs exposes sensitive data somehow. But I trust your decision." Acting on that worry, the maintainer chose to keep codes out of the log (part 3). Acceptance also covers:
- the Keynest state directory rules this ADR relies on, from ADR-0025 part 2: location and defaults, startup checks, owner-only permissions, the single-writer lock and atomic file replacement. The rest of ADR-0025 stays proposed;
- the threat-model changes listed under Consequences. The threat model's text changes with the first implementation PR that writes a key file, because until then it remains true;
- keeping the keyring switched off on the Render test deployment, whose free plan has no persistent disk. The test deployment guide says so once the keyring ships.

The owner decided the following on December 7, 2026 ([roadmap §7](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions), D14). The quotes answer the maintainer's questions:

- **A. Per-user data keys under a master key:** "Yes."
- **B. Default storage of the master key:** "An automatic key file in Keynest folder."
- **C. External key services:** "later."
- **D. Rotation:** "on schedule too. Default cron job set to each 6 months."
- **Follow-up:** "Can confirm all three." This confirmed the maintainer's three proposed defaults:
  - retired master keys are kept for 12 months;
  - data keys rotate automatically at 2^28 encryptions;
  - a scheduled rotation is skipped, with a warning, until the operator confirms a backup of the Keynest folder taken since the last rotation.

The rest of this ADR is the maintainer's design and readings of these answers. Each is labelled where it matters:

- unlock at startup stays an opt-in option, because option B was chosen over making unlock at startup the default;
- external key services means, for example, a cloud KMS or HashiCorp Vault;
- the specific schedule is 04:00 on January 1 and July 1, server time.

**Readiness revision, December 11, 2026 (#456).** The maintainer checked this ADR against `main`, the D5, D11, D13 and D14 decisions, ADR-0024 and ADR-0025, and settled the questions that were left open. The status stayed **Proposed** in that revision (#484). It added:

- keyring restore, with merge rules and a keyring epoch so that codes used before a restore never work again (part 5);
- the unlock-at-startup file format, its KDF floor, and how to change the secret or switch modes (part 2);
- the keyring backup passphrase rules (part 5);
- the migration order with the three floors (part 4);
- an explicit keyring-off mode for hosts without a persistent volume (part 2);
- the data key lifecycle, cache bounds, and the switch to a new data key at the threshold (parts 1 and 3);
- a consistency check of the environment key after import (part 2).

This revision left one question, where codes are shown. D18 settled it (part 3).

## Context

- **One key for everything.** One server-wide vault key (`KEYNEST_VAULT_KEY_HEX` with ID `KEYNEST_VAULT_KEY_ID`) encrypts every user's items. `VaultService` loads that single key. It does not resolve keys by the ID that envelopes record, and the Manager never uses `rewrap`.
- **No rotation.** Changing the key would mean re-encrypting every item at once.
- **Where the key sits.** It is in plain form in the server environment. Anyone who can read that environment and a database backup can decrypt everything.
- **Nonce limit.** With random 96-bit GCM nonces, NIST SP 800-38D limits one key to 2^32 encryptions. A single key for every write is the worst position against that bound.
- **Prerequisites already in place.** [ADR-0024](ADR-0024-seal-v2-envelope.md) authenticated the envelope key ID, which is the prerequisite for selecting keys by ID.
- **ADR-0025.** [ADR-0025](ADR-0025-vault-rollback-detection.md) (accepted December 13, D22) adds the Keynest state directory and derives its anchor and confirmation keys from "the vault key". This ADR amends that derivation (part 2).

## Decision

### 1. Key hierarchy

- **Master key.** The installation has one active 256-bit master key, plus retiring master keys during a rotation. Master keys only wrap data keys; they never encrypt an item.
- **Data keys.** Every user has one active 256-bit data key, which encrypts that user's items. Data keys are stored in a new table, `user_data_keys`, wrapped by a master key. A row holds:
  - the user ID;
  - the data key ID;
  - the wrapped key;
  - the wrapping master key's ID, as a bookkeeping copy;
  - the state (`active` or `retiring`);
  - an encryption counter;
  - timestamps.
- **Key IDs.** Master and data key IDs are strict ASCII:
  - master keys: `mk:` + 32 lowercase hex characters;
  - data keys: `dk:` + 32 lowercase hex characters;
  - the imported legacy key keeps its existing ID, which may be any UTF-8 text ADR-0006 allows. It must not start with `mk:` or `dk:`, or startup refuses.

  A Seal v1 envelope resolves **only** to the legacy key, because its key ID is not authenticated.

  Master and data key IDs are far inside Seal v2's 255-byte limit. The legacy ID is checked against that limit by the ADR-0024 startup validation once v2 writes are enabled.
- **Wrapping.** A data key is wrapped as a Seal v2 envelope (suite `0x0001`) under the master key. The envelope's authenticated key ID names the master key, and the caller AAD is:

  ```
  "keynest:user-data-key" || 0x01 || userId (16) || dataKeyId (16)
  ```

  `userId` is the user's UUID as 16 big-endian bytes. `dataKeyId` is the 16 bytes that the 32 hex characters after `dk:` encode.

  A wrapped data key moved to another user, or relabelled, fails to unwrap. The unwrap path accepts only `mk:` key IDs.
- **Data key lifecycle.**
  - A user's first data key is created on that user's first vault write, in the same transaction. Users with no items have no data key.
  - Each user has at most one `active` data key, enforced by a unique index on the user ID for active rows.
  - Deleting an account deletes its `user_data_keys` rows with it. The user's items then cannot be opened from the current database. Older database backups still hold the wrapped keys, so deletion is not a guaranteed erasure of backups.
- **Items.** Items are Seal v2 envelopes under the user's data key. The envelope's authenticated key ID is the data key ID. The caller AAD stays item AAD (ADR-0025's item AAD v2 once it lands). The item reader accepts only `dk:` key IDs, plus the legacy key until the legacy floor is raised (part 4).
- **Reading an item.**
  1. Parse the envelope's key ID.
  2. Load that data key **for the item's user** (user ID and data key ID must both match).
  3. Unwrap the data key with the master key named by the wrapped envelope's authenticated key ID.
  4. Open the item.

  An unknown key ID, a data key that belongs to another user, a missing master key and a key ID of the wrong kind are each refused with a fixed error that carries no content.
- **Cache.** Unwrapped data keys are kept in memory only, in a bounded cache keyed by (user ID, data key ID). The defaults are 1,024 entries and 10 minutes of idle time (`keynest.keyring.cache.max-entries`, `keynest.keyring.cache.idle-timeout`). Entries are also cleared at shutdown and whenever a rotation changes the key. Clearing heap memory is best effort. Keys are never logged.
- **Nonce volume.** Each data key counts its encryptions in its row, and rotates automatically at 2^28 encryptions (owner-confirmed). With random nonces, the collision probability at that point is about 2^-41.
  - Every write updates the counter in the same transaction.
  - The write that reaches the threshold also creates the user's next data key and makes it active, so later writes never use the old key. Resealing the old items follows in the background (part 3).
  - A database writer who lowers the counter only delays a rotation. Nonces stay random, so the writer cannot choose a repeat; the collision probability simply grows with the real number of encryptions (about 2^-33 at 2^32). A manual data key rotation (part 3) resets it.
  - Master keys wrap only data keys, so their volume is tiny.
- **No public-key cryptography.** D11 does not apply. The design uses only AES-256-GCM, HKDF-SHA-256, HMAC-SHA-256, SHA-256 and Argon2id, which D11 keeps. A future `KeyProvider` adapter, or a per-user custody or sharing design, that uses public keys must apply D11 in its own ADR, for example through the hybrid suite ADR-0024 reserves.

### 2. Where the master key lives

- **The key file (default).** The master keys live in `keyring/keyring.v1`, in the Keynest state directory (ADR-0025). That directory provides:
  - the directory checks;
  - the Docker volume;
  - atomic replacement;
  - the single-instance lock.

  The file holds:
  - a format version;
  - an **epoch**: 128 random bits, generated when the keyring is created and again by every unlock change (part 2) and restore (part 5), so that codes made before one of those never match again;
  - an **operation counter**, which increases with every keyring operation;
  - the date of the last confirmed backup (part 3);
  - the master keys, each with its ID, state (`pending`, `active`, `retiring`, `retired`, `legacy`), creation time and key bytes.

  There is always exactly one **pending** master key: the key the next rotation will activate. It is generated when the keyring is created and again after every rotation, so every backup of the state directory already contains the key the next rotation will use.

  A SHA-256 checksum detects corruption. A bad checksum refuses startup and never regenerates the file. An attacker who can write to the state directory remains out of scope, as in ADR-0025. The file has mode `0600`.
- **New installations.** When there is no keyring file, no vault rows and no `user_data_keys` rows, the first start generates the first master key and writes the keyring file. There is no setup.
- **New installation with an environment key.** If `KEYNEST_VAULT_KEY_HEX` is set on a new installation (Compose sets the demo key), it is imported as the legacy key but never used for writes, which use data keys from the start. Because nothing refers to it, the operator can raise the legacy floor at once. It is then removed after the retention period.
- **The environment key after import.** Once the legacy key is in the keyring, the keyring copy is the one used. If `KEYNEST_VAULT_KEY_HEX` is still set, its bytes and `KEYNEST_VAULT_KEY_ID` must match the legacy entry, or startup refuses with a fixed message. A changed environment key is therefore never used by mistake. The operator may remove the variable once a keyring backup exists (part 5).
- **Missing keyring, existing data: fail closed.** If the keyring file is missing while `user_data_keys` rows exist, or any item envelope names a `dk:` key, startup refuses. It does not generate a new master key, even when `KEYNEST_VAULT_KEY_HEX` is still set. The operator restores the keyring backup (part 5). Vault rows with no keyring file, no environment key and no `user_data_keys` rows also refuse startup.
- **Unlock at startup (opt-in, D5).** With `keynest.keyring.unlock=passphrase`, the keyring file is stored as a Seal v2 envelope under a key derived with Argon2id from an operator unlock secret. The secret is read once at startup from `KEYNEST_KEYRING_UNLOCK_FILE`, for example a container secret. A terminal prompt is offered only when one is attached.
  - The keyring file at rest is then useless without the secret.
  - The secret file itself must not live on the same disk as the state directory backup. The operator page explains this.
  - Every restart needs the secret, and losing the secret loses the vault.
  - **The secret** follows ADR-0012's passphrase rules: at least 15 Unicode code points, at most 1,024 UTF-16 code units, not only whitespace, encoded as UTF-8 without trimming. A file of 64 hex characters from a random generator also meets them. The file is read once and its contents cleared from memory after derivation, on a best-effort basis.
  - **The KDF** is Argon2id v1.3 with a 16-byte random salt and a 32-byte output. The parameters are stored with the file. They must be at least ADR-0012 profile 1 (64 MiB, 3 passes, 4 lanes); lower values in a file are refused.
  - **The file format.** A plain header (a magic value, the format version, the mode, the KDF parameters and the salt) followed by a Seal v2 envelope (suite `0x0001`, key ID `keynest.keyring.unlock`) of the keyring contents. The caller AAD binds the header:

    ```
    "keynest:keyring" || 0x01 || formatVersion (1) || mode (1) || memoryKiB (4, BE) || passes (4, BE) || lanes (4, BE) || salt (16)
    ```

    A changed parameter, salt or mode therefore fails to open. GCM authenticates the file, so the SHA-256 checksum is used only in the default mode. A wrong secret and a damaged file give the same fixed refusal, and the file is never regenerated.
  - **Changing the secret, or switching modes.** This is a code action, `unlock-change`, whose scope is the target mode. The request start reads the keyring with the current setting, then writes the code and stops. For a new secret it also needs `KEYNEST_KEYRING_NEW_UNLOCK_FILE`. The start with the code rewrites the file atomically in the target mode, with a new salt and a new epoch. Older state-directory backups stay in the old mode, under the old secret, so the operator page asks for a fresh backup after the change.
  - **As built.** `keynest.keyring.unlock` (`none` by default, or `passphrase`), `keynest.keyring.unlock-file`, `keynest.keyring.unlock-change` and `keynest.keyring.new-unlock-file`. The file shares the backup format's code with a second kind: header `KNKEYRNG`, version 1, mode byte 1 (unlock), the Argon2id parameters and the salt (38 bytes), then a Seal v2 envelope under key ID `keynest.keyring.unlock` with the AAD above, so a backup file never opens as a keyring file or the reverse, and the floor (and the ceiling of 1 GiB, 16 passes, 16 lanes) is checked before any derivation. The plain keyring file, inside the envelope, keeps its own checksum. The secret derives one key per start and is then cleared; the derived key, its parameters and its salt stay in memory until shutdown, so the running API rewrites the file (a scheduled rotation) with a fresh nonce under the same salt and needs no second copy of the secret. A new installation started in unlock mode creates the file in that mode. A file in the other mode, or a backup file in place of the keyring file, refuses with a fixed message naming the setting; it is never converted. Without an unlock file, a prompt is shown only when `System.console()` is a terminal (`Console.isTerminal()` where it exists); otherwise the start refuses. `unlock-change` is one code action per start (HKDF label `keynest-keyring/v1/unlock-change`, scope `none` or `passphrase`). Its target is `passphrase` when `KEYNEST_KEYRING_NEW_UNLOCK_FILE` is set and `none` otherwise; startup validation refuses a change that stays in `none`. The confirmed start writes the file with a new epoch and the next counter, reads it back and opens it with the target mode's key (derived once from the new secret), deletes the code file and stale code files, and stops with the settings for the next start. The new secret is read only from a file, never from a prompt, so the operator has a copy before the old one stops working. A restore writes the merged keyring in the current mode.
- **Keyring switched off.** `keynest.keyring.enabled` defaults to `true`. With `false`, the API behaves as today: the server-wide environment key, no keyring file, no data keys, no rotation.
  - It exists for hosts without a persistent volume, where a key file would be lost at the next restart. Some free container hosts restart on a fresh file system.
  - Startup refuses it while any `user_data_keys` row exists or any item envelope names a `dk:` key, because turning the keyring off after migration would make items unreadable.
  - Turning it back on later is the upgrade path in part 4.
  - The startup log says that the keyring is off and that the vault key lives only in the environment.
  - With the keyring on, the startup log of a new installation names the keyring file's path and says that it must be on a persistent volume and backed up. Keynest cannot tell an ephemeral file system from a persistent one, so the operator page says this first.
- **External key services** (for example a cloud KMS or HashiCorp Vault Transit) come later, behind a narrow `KeyProvider` interface: wrap, unwrap, list, rotate. They need their own ADR.
- **Amending ADR-0025.** The anchor keys and the confirmation-code key move from "the vault key" to the active master key.
  - **If ADR-0025 lands first:** its keys derive from the legacy environment key. When the keyring is created, the legacy key is treated as a retiring key for anchor verification. Each user's log is compacted under the master key, starting from the verified in-memory anchor state as in ADR-0025 compaction, so a database rollback cannot become trusted on the way.
  - **If this ADR lands first:** ADR-0025 derives from the master key from the start.
  - **Each log names its key.** Every log snapshot and the first record after it carry the ID of the master key their keys derive from. Verification looks that key up in the keyring. A log whose key is missing from the keyring cannot be verified, which part 5 handles.
  - **Cron format.** ADR-0025's compaction schedule uses the same Spring 6-field cron format as the rotation schedule below; its default is `0 30 3 * * *`.
  - Using the master key both to wrap data keys (AES-GCM) and as HKDF input is acceptable. These are unrelated primitives with no known cross-use attack, and the HKDF labels separate the derived keys.

### 3. Rotation

**What rotating the master key does, and does not, protect.**
- It re-wraps data keys without changing them.
- A leaked master key together with any copy of the database (current or old) still decrypts every item after a rotation.
- Scheduled master-key rotation therefore limits how long one master key is in use. It does **not** recover from a leaked key. Part 3's compromise procedure does.
- Every state-directory backup also contains the pending key (below). A leaked state-directory backup therefore reveals the next master key too, and a later scheduled rotation gives no protection against that leak. Only the compromise procedure does.

**Master key rotation.**
1. Activate the **pending** master key, mark the previous active key `retiring`, and generate a new pending key. The keyring file is written atomically.
2. Re-wrap every data key under the new master key, in bounded batches, one database transaction per batch. Progress is judged by the authenticated key ID **inside each wrapped envelope**, never by the bookkeeping `master_key_id` column. A database writer who edits that column cannot make a row look finished. A restart resumes where it left off.
3. Re-sign the anchor logs (part 2) when ADR-0025's anchor is enabled.
4. Before marking the retiring key `retired`, check that every `user_data_keys` row unwraps under the new key and that no anchor log refers to the old key. Only then is it marked `retired`.

Items are not re-encrypted.

**Retention.** Retired keys stay in the keyring file for `keynest.keyring.retired-retention`, default 12 months (owner-confirmed). During that time an older database backup can still be restored.

- **Removal after retention.** After the retention period, the key bytes are removed from the current file, leaving only the key's ID and dates.
- **Removal waits while anything refers to the key.** Bytes are never removed while any `user_data_keys` row, item envelope or anchor log still refers to the key, judged by envelope key IDs.
- **Restored rows are re-wrapped.** At startup and before every rotation, a sweep re-wraps any data key whose envelope does not name the active master key, and re-seals items still under the legacy key once migration is enabled. A retired or legacy key that restored rows still reference goes back to `retiring` until the sweep has moved them.
- Removal does not reach older disk blocks, file-system snapshots or earlier state-directory backups.
- Database backups older than the retention period need a keyring backup from their own time (part 5).

**Scheduled rotation.**
- The schedule is `keynest.keyring.rotation.cron`: a Spring 6-field cron expression (seconds first), in server time.
  - Default: `0 0 4 1 1,7 *`, which is 04:00 on January 1 and July 1.
  - `-` disables it.
  - A 5-field expression fails startup.
- **Backup gate (owner-confirmed).** A scheduled rotation is skipped, with a warning logged on every skipped run, until the operator has confirmed a backup of the state directory taken since the last rotation. Before the first rotation, "since the last rotation" means since the keyring was created. The confirmation is a one-time code (below), recorded in the keyring file.
- **Why the gate exists.** After a rotation, the database needs the newly active master key. Because that key was the **pending** key, every state-directory backup taken since the previous rotation already contains it. The gate requires such a backup, so after a gated rotation at least one confirmed backup holds every key the database needs. Without the pending key, a backup taken before a rotation would hold only the old key, and losing the state directory after the rotation would lose the vault.
- **Manual rotation and the compromise procedure bypass the gate.** Manual rotation also activates the pending key. If no confirmed backup contains that key, for example after an earlier manual rotation with no backup since, the request start says so plainly. Performing the rotation then needs a separate code for that acknowledgement. The compromise procedure cannot reuse the pending key, because it may have leaked with the rest. It generates fresh keys and tells the operator to back up the state directory immediately.
- **Missed runs.** A run missed while the server was down is not caught up; the next run follows the schedule. The operator page says that a long outage around January 1 or July 1 can delay a rotation by six months.
- **Mutual exclusion.** Rotation, ADR-0025 compaction (default 03:30) and the migration jobs never run at the same time. Each takes the writer lock and yields to a running job.
- A scheduled rotation records a security event.
- **As built.** `KeyringScheduledRotation` runs in the API on `keynest.keyring.rotation.cron` (Spring's `@Scheduled`, so `-` registers no task) and only where the keyring is on. Startup validation refuses anything but six fields that `CronExpression` parses, or `-`. A run rotates only when `pendingKeyBackedUp()` holds, the same check as the manual request, and never uses the unbacked acknowledgement; skipped runs log a warning each time and change nothing, and so does a full keyring. A rotating run writes the new keyring file atomically, removes stale code files, then re-wraps and retires with the same sweep as a manual rotation while the API serves. To swap the keyring under a running API, `KeyringHolder` keeps the current keyring behind a read/write lock: a vault write that creates a data key holds the read lock until its transaction completes, and the rotation takes the write lock with a bounded wait (six tries of ten seconds), writes the file and only then swaps, so no committed data key is wrapped under a key the file does not hold as active or retiring. While the rotation waits for the write lock, new readers of the keyring queue behind it, so vault reads and writes that need it pause for at most that wait; a write that holds the read lock can still read it (the lock is reentrant for readers). The old keyring's bytes are cleared after the swap. A file that cannot be written leaves the current keyring active; failing to delete stale code files is logged and does not stop the run (those codes are bound to the old counter); a re-wrap that stops halfway leaves the old key retiring for the next start to finish. Shutdown waits up to two minutes for a running keyring job before the keyring is cleared. Mutual exclusion is a process-wide keyring job lock: the legacy migration and data key reseal ticks skip a pass while a rotation holds it, and a rotation waits up to five minutes for them, then skips with a warning. With Spring Boot's default single scheduler thread the jobs already run one after another, and the lock keeps them apart if the pool is made larger. One instance holds the state directory lock, so a process lock is enough; ADR-0025 compaction takes the same lock (#509). Each run records a `KEYRING_ROTATION_SCHEDULED` security event (`SUCCESS`, `REJECTED` for the backup gate or a full keyring, `ERROR` when busy or failed) with no key ID or code.

**One-time codes.** Each code is an HMAC-SHA-256 under a key derived from the active master key, with an HKDF label per action:
- `keynest-keyring/v1/rotate`;
- `keynest-keyring/v1/rotate-data-keys`;
- `keynest-keyring/v1/rotate-unbacked` (the acknowledgement that a manual rotation activates a key no confirmed backup contains);
- `keynest-keyring/v1/backup-confirmed`;
- `keynest-keyring/v1/compromise`;
- `keynest-keyring/v1/unlock-change` (part 2).

The MAC input is the action's scope (all users, one user ID, or the target unlock mode), the keyring's epoch and its operation counter. A code is encoded as 16 base32 characters (80 bits), as in ADR-0025. Byte for byte, the HKDF uses an empty salt and the active master key as input key material, and the MAC input is the scope's length in one byte, the scope in UTF-8, the 16-byte epoch and the counter as 8 big-endian bytes; the code is the first 10 bytes of the MAC. `scripts/generate-keyring-code-vectors.py` writes the known answers. The restore code is the one exception to the key above, because it must work when the keyring is lost (part 5).

- To get a code, the operator starts once with `keynest.keyring.<action>=request` (plus `keynest.keyring.scope=<userId>` for one user). The start writes the code to its code file (below) and stops.
- The next start with `keynest.keyring.<action>=<code>` performs the action and increases the operation counter.
- A code left set in the configuration therefore no longer matches, and refuses startup.
- A code for one action or scope never works for another.
- A database writer sees none of the inputs that matter and does not know the key.
- **Where codes are shown (D18).** Codes never appear in the API log, so the log rule in `AGENTS.md` needs no new exception.
  - A request start writes the code to `keyring/codes/<action>.code` in the state directory, with the same atomic replacement as the keyring file. The `keyring/codes/` directory is mode `0700` and the file `0600`, both owned by the API user. The file holds the code together with its action, scope, epoch and operation counter, so a later start can tell when it is stale without recomputing the code. One file per action means a second request for the same action replaces the first file; the first code still works until the counter moves, and the operator page says to use the latest file. The log records only that a code was issued, for which action, and the file's path.
  - The operator reads the file, for example with `docker compose exec api cat <path>`, and passes the code in the next start.
  - The file is deleted when its code is used, and at any start whose epoch or operation counter no longer matches the values stored in it, which covers a restore and any later operation. A stale code therefore does not stay on disk.
  - A backup of the state directory taken between a request start and the confirmed start holds a code that is still valid. The operator page says that `keyring/codes/` may be left out of backups. Restoring the state directory as files brings back the keyring at its older epoch and counter together with any code file of that time, so such a code works again until the next operation (Residual risks).
  - Hosts where the operator cannot read the state directory cannot use code actions. They cannot confirm a backup, so a scheduled rotation is skipped on every run, and they have no manual rotation, compromise procedure, restore or unlock change. Such hosts run with the keyring switched off, or give the operator a way to read the file. The operator page says so. The Render test deployment keeps the keyring off.
  - ADR-0025's confirmation and re-anchor codes should use the same channel when that ADR is accepted.

**Data key rotation.**
- A data key rotates automatically at the 2^28 threshold, or by code for one user or all users.
- Rotating creates the new data key and makes it active at once, so new writes use it. The old key becomes `retiring`.
- It re-encrypts that user's items under a new data key through the ADR-0024 migration mechanism: restart-safe progress, the owner lock, and failures counted and retried.
- The old data key stays `retiring` until no item envelope's authenticated key ID refers to it. It is then deleted.
- **As built.** `keynest.keyring.rotate-data-keys` (`request`, then the code) with `keynest.keyring.scope` (`all` or one user ID, bound into the code's MAC input as part 3 defines). The confirmed start moves every active data key in the scope to `retiring` in one statement, before the keyring's operation counter moves, so a crash between the two leaves the keys retiring and the code still valid for a retry that finds nothing left to rotate. The new data key is created lazily, at the user's next write or by the reseal, and is active from its creation; no write ever uses a retiring key. The reseal is a separate background job (`VaultDataKeyReseal`, every `keynest.keyring.reseal.interval-millis`, `keynest.vault.seal-migration.batch-size` items per batch) rather than a target of the Seal migration pass, because it runs whenever the keyring is on, also with the Seal migration off. It keeps the mechanism's properties: progress is read from each envelope's authenticated key ID, each item moves under its owner's lock, an item that fails is counted, never named, and retried in a later pass, and its key stays `retiring`. Deletion re-reads every envelope of that owner under the owner's lock and deletes only keys that no envelope names, and only on the pass after the one that first found the key unused, so that a read which loaded an item just before its reseal still finds the old key. Restoring a database backup from before the rotation brings the old keys back as active, so the operator rotates again. Keys retired at the threshold are moved and deleted by the same job. The code vectors cover the action for all users and for one user.

**Compromise procedure.** This is used when a master key may have leaked. The `compromise` code:
1. rotates the master key;
2. rotates **every** data key, which reseals every item;
3. removes the compromised key's bytes from the current keyring file, with no retention period, as soon as the check before retirement passes.

Database backups taken before the procedure then need a keyring backup from their own time to be restored, and that keyring backup contains the compromised key.

The operator page lists this as the only response to a suspected leak. It also says what remains exposed: database backups and state-directory backups taken before the procedure.

- **As built.** `keynest.keyring.compromise` (`request`, then the code; HKDF label `keynest-keyring/v1/compromise`, scope `all`, with a known-answer vector). It always covers every user, so `keynest.keyring.scope` is refused with it, and it is one code action per start. The confirmed start skips the backup gate and runs in this order:
  1. every active data key becomes `retiring` in one statement, before the keyring file changes, as data key rotation by code does, so a failed keyring write leaves the code valid for a retry that finds nothing left to retire;
  2. a new keyring file is written atomically, with the operation counter moved on and the epoch kept: the active, pending and retiring master keys become `retiring` and carry a **compromised** mark, and fresh active and pending keys are generated. The pending key is never activated, since it may have leaked with the rest, and it becomes a marked retiring key, so that any data key unexpectedly wrapped under it is re-wrapped before it goes. The new pending key is dated after the last confirmed backup, so the gate waits for a new one;
  3. the sweep re-wraps every data key under the new active key, as for a rotation;
  4. when the check before retirement passes, each marked key becomes `retired` and its bytes are removed at once, whatever the retention, and the mark is cleared. If the check does not pass, the marked keys stay retiring with their bytes, and any later start or rotation whose sweep passes the check removes them.

  The mark is bit 1 of each key's flags byte in the keyring file (bit 0 is the demo mark). It is allowed only on a retiring key that has its bytes, so a file always loses it once the key retires. The format version stays 2: a build without the procedure refuses a file with the bit set as malformed, which only happens while a marked key is still retiring. A restore keeps the mark as the current keyring file has it; a marked key that only the backup holds joins as retired without it, and a restore with no keyring file in place takes the backup's marks as they are. Retired keys that still have their bytes and the legacy key are left in place, and the start logs a warning for each, because they keep older database backups restorable and their removal is retention's or the legacy floor's. Restoring a keyring backup from before the procedure brings the compromised keys back as retired keys, which is how an older database is restored; since running the procedure again marks only keys in use, the operator page asks for one start with a retention of zero, which removes the bytes of every retired master key no data key names, and then for the procedure again. Every start warns while a marked key still holds its bytes. The rotation of every data key and the reseal are the ones data key rotation by code uses.

### 4. Migrating from the server-wide key

- **First start of an upgraded installation.** When there are vault rows and `KEYNEST_VAULT_KEY_HEX` is set, but there is no keyring file, **no `user_data_keys` rows and no item envelope naming a `dk:` key**, the first start:
  - generates a master key (and the pending key);
  - writes the keyring file;
  - imports the environment key as a **legacy key** with its existing ID and state `legacy`, used only for reading and for writes until migration (below).

  No item is touched.
- **Writes before and after migration.**
  - Until the operator enables the migration, an upgraded installation keeps writing as today: the legacy key, with the configured ADR-0024 Seal format.
  - Once `keynest.keyring.migration.enabled=true`, new writes use the user's data key, which needs `keynest.vault.seal-format=v2`. Startup refuses the migration otherwise.
  - New installations write with data keys from the start. Keyring mode therefore requires Seal v2: on a new installation the effective writer is v2 whatever `seal-format` says, and the startup log states this.
- **The migration pass.**
  - Each user gets a data key, and that user's items are resealed from the legacy key to the data key.
  - This uses the ADR-0024 migration mechanism.
  - When ADR-0025 is implemented, this pass also moves items to item AAD v2.
- **One target per row.** The Manager has one migration pass. For each row it computes the target from the current settings: Seal v2, the user's data key once the keyring migration is enabled, and item AAD v2 once ADR-0025's AAD migration is enabled. A row that is short of the target in any way is resealed once, straight to the target, and never downgraded.
  - Rows that the ADR-0024 migration already moved to Seal v2 under the legacy key are resealed once more to reach their data key. That is unavoidable, because the key changes.
  - An installation that waits until both this ADR and ADR-0025 are implemented reseals each item exactly once. The operator page says so, and also that waiting leaves the server-wide key in use longer.
- **The three floors.** Each floor is operator configuration and refuses startup while any row is still below it.
  - Raise them in this order once the pass reports no pending rows: `keynest.vault.seal-floor=v2` (ADR-0024), then `keynest.vault.aad-floor=v2` (ADR-0025), then `keynest.keyring.legacy-floor=refuse` (below). A data-key row is always Seal v2, so the legacy floor never passes before the Seal floor could.
  - Lower them in the reverse order before restoring an older database backup (part 5).
- **Legacy floor.** Once no item envelope refers to the legacy key, the operator sets `keynest.keyring.legacy-floor=refuse`.
  - Reads then refuse the legacy key.
  - Startup refuses that setting while items still refer to it.
  - The API stops reading `KEYNEST_VAULT_KEY_HEX`, and the operator removes it.
  - The legacy key's bytes are removed from the file after the retention period.
- **Demo key.** `KEYNEST_ALLOW_DEMO_VAULT_KEY` (development only) is imported with a `demo` mark. The `prod` and `production` profiles refuse a keyring that contains a demo-marked key in any state (ADR-0006 §2, T08). The packaged demo works without the environment key on later starts only once its Compose file mounts a state volume.

### 5. Backups

A database backup without its keyring is unusable, and a lost keyring cannot be recovered. The operator page says this first.

- **Back up both, separately.** Back up the state directory (keyring and anchor) and the database separately, never together in one archive. Each needs the care of a password, and after every rotation the state directory backup must be refreshed (part 3).
- **Keyring backup.** `keynest.keyring.backup=<path>` writes a copy of the keyring encrypted under an operator passphrase, with Argon2id and Seal v2. The passphrase is read from `KEYNEST_KEYRING_BACKUP_PASSPHRASE_FILE`. Operators can keep it offline.
  - It never overwrites an existing file.
  - It writes with mode `0600` and does not follow symbolic links.
  - Left set in the configuration, it refuses startup instead of rewriting the file on every start.
  - **The passphrase** follows ADR-0012's rules (at least 15 Unicode code points, at most 1,024 UTF-16 code units, not only whitespace). The KDF and the file format are those of the unlock mode (part 2), with mode `backup`, the key ID `keynest.keyring.backup` and the AAD label `keynest:keyring-backup`. A backup file therefore never opens as a keyring file, or the reverse.
  - **Backup file, as built.** The header is `KNKEYRNG`, the version byte 1, the mode byte 2 (backup), then the Argon2id memory in KiB, passes and lanes (4 bytes each, big-endian) and a 16-byte random salt: 38 bytes. A Seal v2 envelope under key ID `keynest.keyring.backup` follows, holding the keyring file. Its AAD is `keynest:keyring-backup`, the byte 1, then every header byte after the magic, so a changed parameter or salt fails authentication. New backups use 64 MiB, 3 passes and 4 lanes. On read, parameters below that floor, or above 1 GiB, 16 passes or 16 lanes, are refused before any key derivation, so a file cannot weaken the KDF or exhaust memory.
  - **The passphrase file, as built,** is strict UTF-8 of at most 3,074 bytes. One line break at its end (LF or CRLF) is removed, because editors add one; nothing else is trimmed.
  - The operator page says to remove the passphrase file after the backup start, and to keep the passphrase offline and apart from the backup file.

**Restoring a keyring backup.** This brings back keys after the keyring file is lost, or adds back keys that an older database backup needs.
- **Request.** The operator starts once with `keynest.keyring.restore=request`, `keynest.keyring.restore-from=<path>` and `KEYNEST_KEYRING_BACKUP_PASSPHRASE_FILE`. The start opens the backup (a wrong passphrase and a damaged file give the same fixed refusal), works out the merged keyring described below, logs counts only (keys added, keys already present, rows and anchor logs whose key would still be missing), writes the code to `keyring/codes/restore.code`, and stops.
- **The restore code** cannot use the active master key, because the keyring may be lost. It is an HMAC-SHA-256 under a key derived with HKDF from the **backup's** active master key, info `keynest-keyring/v1/restore`. The MAC input is the SHA-256 of the backup file, the current keyring's epoch and operation counter (or a fixed marker when there is no keyring file), and the counts that the request start logged. Only someone holding the passphrase can compute it, and a changed backup, keyring or database state no longer matches.
  - **Byte layout, as built.** The MAC input is SHA-256 of the backup file (32 bytes), SHA-256 of the current keyring file or 32 zero bytes (32), a database digest (32), the current epoch or 16 zero bytes (16), the current counter or 0 (8, big-endian), then keys added, keys present, removed key bytes restored and keys still missing (4 bytes each, big-endian) and whether a rotation is completed (1). The database digest is SHA-256 over the master key IDs that stored data keys are wrapped with, sorted by their UTF-8 bytes, each as its length in one byte and its UTF-8, then one byte that is 1 when items under the legacy key exist. It binds the counts to the rows they came from, since two databases can give the same counts. The code takes the first 10 bytes of the MAC in base32, as other codes do. `scripts/generate-keyring-code-vectors.py` writes the known answers.
  - **The setting is `keynest.keyring.restore-from`**, not `restore.from`: Spring cannot bind `keynest.keyring.restore` as a value and as a group of nested settings at once.
  - **Anchor logs, as built.** The request and confirmed starts log how many anchor logs name a master key that the merged keyring has no bytes for, and warn that with the anchor on the next start reports them as unverifiable and writes a re-anchor code. The count is not in the MAC input: the logs are files in the state directory, which the code does not bind, and the anchor checks them itself at the next start.
- **Confirmed start.** The start with `keynest.keyring.restore=<code>` recomputes everything, refuses on any difference, then writes the merged keyring atomically, in the mode the current unlock settings select, and continues. A code left set afterwards no longer matches, because the epoch changed, and refuses startup like any other used code.
- **Merge rules.**
  - The result holds every key from both files. A key ID present in both with different bytes refuses the restore, because that means damage or tampering.
  - A key whose bytes were removed from the current file after retention gets them back from the backup. The sweep (part 3) then marks it `retiring` while rows or anchors still use it, and `retired` otherwise, with retention counted from its original retirement date.
  - **When a current keyring exists,** its active and pending keys stay as they are.
  - **As built, with a current keyring:** keys only the backup has join as `retired` (keeping the date of a key the backup already had retired, otherwise from the restore's date), or as the legacy key when the current keyring has none; two different legacy keys refuse. If stored data keys already use the current keyring's **pending** key, the file is older than the database (a state directory copy put back after a rotation): the restore refuses and asks the operator to move the file aside, so that the lost-keyring rule below completes the rotation.
  - **When the keyring was lost,** the backup's active key becomes active. If any `user_data_keys` envelope names the backup's **pending** key, a rotation happened after the backup: the restore completes it, making that key active, the previous one `retiring`, and generating a new pending key. This is why every backup holds the pending key.
  - If any row still names a master key that the merged keyring lacks, the restore refuses and says a newer backup is needed.
  - The operation counter becomes one more than the larger of the two counters, and the **epoch is regenerated**. Every code made before the restore, including one left in the configuration, therefore stops matching, even though the backup's counter was lower.
  - The backup confirmation date comes from the current file when it exists. When the restore had to generate a new pending key, the confirmation is cleared, so the next scheduled rotation waits for a fresh backup. The operator page says to back up the state directory right after any restore.
  - Demo marks are kept, and `prod` still refuses a demo-marked key (part 4).
- **Anchors after a restore.** Anchor logs signed under a key that the merged keyring holds verify as usual. A log signed under a key it lacks, for example a newer key lost with the keyring, cannot be verified. Startup refuses and reports it as an `unverifiable log` in ADR-0025's mismatch summary. The ADR-0025 re-anchor code, now derived from the active master key, then rebuilds that user's log from the database as it is. That is the same decision as any re-anchor: accepting the current database as the truth.

**Restoring a database backup.**
1. Stop the API and lower the floors in reverse order (part 4).
2. Restore the database.
3. Restore a keyring backup only if startup reports a missing master key.
4. Start: the sweep re-wraps restored data keys under the active master key.
5. Re-anchor with the ADR-0025 code.
6. Run the migration again for any rows from before it.
7. Raise the floors in order.

Data keys unwrap as long as their master key is still in the keyring, which retention covers. A database older than the retention period needs a keyring backup from its own time.
- **Portable `.keynest` exports** (ADR-0012) are unaffected: they are encrypted with the owner's passphrase, not server keys.

### 6. Rotation drill

The roadmap's drill is a test with real API starts:
1. create items;
2. back up the database and the keyring;
3. confirm the backup;
4. rotate the master key;
5. rotate a data key;
6. restore the older database backup;
7. re-anchor with ADR-0025's confirmation code;
8. reveal every item.

Two rollback variants restore the keyring backup as well:
- **Merge:** onto the current, newer keyring, after the retired key's bytes were removed. Every item must reveal.
- **Lost keyring:** with the keyring file deleted after the rotation. The restore must complete the rotation from the pending key, and every item must reveal.

The upgrade path is drilled too: an installation on the environment key migrates to data keys, raises the legacy floor, then restores a database backup from before the migration with the floors lowered, and every item reveals.

The drill runs in CI, like the ADR-0024 rehearsal, and the operator page repeats it as a manual drill.

- **As built (first slice).** `KeyringRotationDrillTest` starts the real API for each step against one named in-memory H2 database (kept open between starts) and one state directory, backs up the database with `SCRIPT TO` and restores it with `RUNSCRIPT FROM`. Step 5 rotates a data key at the threshold: the drill sets the key's encryption count to 2^28 and checks that the next write uses a new data key and leaves the old one retiring and readable. Data key rotation by code joined the drill with the second slice: after the threshold step, the reseal moves the old key's items and deletes it, then a code rotates one user's data keys, the reseal moves that user's items, and every item still reveals. With ADR-0025's anchor steps, the drill and its two rollback variants run with the anchor on: step 4 checks that every log now names the new active key, and step 7 refuses with `older` and `missing` rows and accepts the database with the re-anchor code, which is deleted after use. The variants change no item after the backup, so their restored database matches the anchor. The upgrade drill keeps the anchor off. The upgrade drill writes Seal v1 and v2 items under the environment key with the keyring off, migrates with it on, raises both floors, restores the database from before the migration, checks the legacy floor's refusal with its count, then lowers the floors, migrates again and raises them. The lost-keyring variant then also restores the older database backup, and every item still reveals. Every test also checks that no master key (hex or Base64), code, passphrase or secret reaches the log. The keyring is on by default from the same change.

## Consequences

- **Benefits.**
  - Master-key rotation is cheap: it re-wraps data keys and does not re-encrypt items.
  - Nonce use is spread over per-user data keys.
  - A suspected leak has a defined recovery: the compromise procedure.
  - Teams, sharing and per-user custody can build on per-user data keys.
  - New installations need no key setup.
- **Costs.**
  - A new table, a keyring file and a resealing migration for existing installations.
  - Scheduled jobs: rotation, plus the ADR-0025 compaction.
  - A bounded cache of unwrapped data keys.
  - A counter update on every write.
  - A backup confirmation after each rotation.
  - The keyring file becomes the most important file to back up: losing it loses the vault.
- **Threat model changes, recorded by this acceptance (Status). The threat model's text changes with the first implementation PR that writes a key file.**
  - The default mode puts the master key in **durable storage** (the key file), and in its backups. That contradicts security objective 1 ("vault keys never appear in durable storage") and the asset row "Vault key and demo key: runtime configuration/process memory; never database state". Both must be reworded.
  - This exposure is different from today's, not clearly smaller: today the key is in the environment; by default it would be in a file and its backups.
  - Unlock at startup moves the secret elsewhere and reduces the exposure at rest, but only if the unlock secret is kept apart from the state directory.
  - T08 (demo key) and T12 (data loss, now including keyring loss) change too.
  - With the keyring switched off, the exposure stays as today's.
- **Residual risks.**
  - Anyone who can read the state directory, or its backup, and the database can decrypt everything in the default mode.
  - Retired keys kept for the retention period still decrypt older database backups. That is intended for recovery; the compromise procedure skips retention.
  - Key bytes removed from the current file can survive in disk blocks, snapshots and earlier backups.
  - A single API instance writes the keyring, as with ADR-0025, until a shared store exists (E3). Hosts that run an old and a new instance side by side during a deploy must stop the old one first, as ADR-0025 already requires.
  - An installation that keeps the keyring switched off keeps every risk of the server-wide key.
  - A file-level restore of the state directory brings back code files with the keyring's older epoch and counter, so those codes work again until the next operation. Using one still needs control of the server's configuration, and in unlock mode or for a restore also the unlock secret or backup passphrase.

## Alternatives considered

- **Flat keyring, without per-user keys.** Every rotation would re-encrypt every item. The owner chose per-user data keys.
- **Unlock at startup as the default.** Stronger at rest, but every restart needs a person or an injected secret. The owner chose the automatic key file as the default.
- **Keep the key in the environment.** Kept as a legacy path until migration, and as the keyring-off mode for hosts without a persistent volume.
- **External key services now.** Deferred by the owner. The `KeyProvider` interface keeps the door open.
- **Per-item keys.** Finer than needed at Keynest's scale.

## Required evidence before an implementation is accepted

1. **Hierarchy.**
   - Known-answer vectors for data-key wrapping from an independent generator.
   - Negative tests, each failing with a fixed error:
     - a wrapped data key moved to another user;
     - a relabelled data key ID;
     - an item naming another user's data key;
     - key IDs of the wrong kind on either path;
     - a legacy key ID that collides with `mk:` or `dk:`;
     - an unknown master key.
   - Cache tests: keyed by user and data key, bounded, evicted, cleared on rotation, nothing logged.
   - A user's first write creates exactly one active data key, concurrent first writes included, and account deletion removes the user's rows.
2. **Keyring file.**
   - Generation on a new installation.
   - Fail-closed refusal when the file is missing while `user_data_keys` rows exist, even with the environment key set.
   - A bad checksum refuses startup and never regenerates.
   - Permissions and atomic replacement.
   - Unlock at startup with a correct, wrong or missing secret; KDF parameters below the floor; a changed header byte.
   - Changing the unlock secret and switching modes in both directions, each with a new epoch.
   - A changed environment key after import refuses startup; a removed one does not.
   - Keyring switched off: today's behaviour, and refusal while data keys or `dk:` envelopes exist.
3. **Rotation.**
   - Master rotation is restart-safe mid-batch, with progress judged from the authenticated envelope key IDs, so an edited `master_key_id` cannot skip a row.
   - The check before retirement.
   - Anchor logs are re-signed from the verified in-memory state.
   - Retention removes the key bytes from the file.
   - The scheduled trigger and the backup gate (skipped with a warning, resumed after confirmation).
   - Missed runs.
   - Mutual exclusion with compaction and migration.
   - Codes:
     - a correct code;
     - a wrong code;
     - a code left set;
     - a code for the wrong action or scope;
     - a code from before an epoch change;
     - where codes are shown (D18): log capture shows no code in any log line during request and confirmed starts, restore included; the code file is written atomically with mode `0600` in a `0700` directory; the file is deleted when the code is used and at a start whose epoch or counter is stale, including after a restore.
   - Data key rotation at the threshold and by code, with the crossing write already using the new key.
   - The pending key is present in every keyring, activated by rotation and regenerated after it.
   - The sweep re-wraps restored rows, and removal waits while anything still refers to a key.
   - The compromise procedure, with immediate removal of the old key.
4. **Migration.**
   - Legacy import on upgrade.
   - Writes before and after migration is enabled.
   - The v2 requirement.
   - Combined resealing with the ADR-0025 item AAD v2 pass: each row resealed once per pass, never downgraded.
   - The three floors raised in order, refused out of order or with pending rows, and lowered in reverse.
   - Restart and concurrency.
   - The legacy floor at startup and on reads.
   - The environment key is no longer read once the floor is raised.
   - A demo-marked key is refused under `prod`.
5. **Backups.**
   - The keyring backup: no overwrite, mode `0600`, no symlinks, refused when left set.
   - The backup passphrase rules, and a backup file refused as a keyring file and the reverse.
   - Restoring the keyring backup: request and confirmed start, a wrong passphrase, a changed backup or state between the two starts, conflicting bytes for one key ID, a key still missing after the merge, completing a rotation from the pending key, the new epoch and counter, and an unverifiable anchor log.
   - The rotation drill, its two rollback variants and the upgrade drill in CI.
6. **Docs.**
   - Operator page for keys: what to back up and why, refreshing the backup after each rotation, default and unlock modes, schedule, backup gate and retention, the compromise procedure, upgrade and migration, the drill.
   - Threat model updates: security objective 1, the key asset row, T05, T08, T12.
   - A database-migrations entry for the new table.

## Questions

**Settled in the December 11 revision.** None of the earlier questions blocks acceptance any more:
- keyring restore: part 5;
- unlock at startup (KDF floor, AAD, changing the secret, switching modes): part 2;
- the keyring backup passphrase: part 5;
- the migration order with the three floors: part 4.

**Settled by D18.** Where codes are shown: an owner-only file in the state directory, never the API log (part 3).

**Deferred.** An automatic encrypted keyring backup to a configured second location. The owner-confirmed backup gate, one confirmation per rotation, is the first version. A second location is a later feature with its own decision.
