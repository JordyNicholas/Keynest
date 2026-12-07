# ADR 0026 — Keyring, per-user data keys and rotation

## Status

**Proposed** — December 7, 2026 (America/Sao_Paulo), #456. It is not accepted. Nothing in it is implemented or approved by inference. Acceptance needs a recorded maintainer decision on the PR that changes this status. Implementation then goes through focused major PRs that carry the evidence listed below.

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

## Context

- **One key for everything.** One server-wide vault key (`KEYNEST_VAULT_KEY_HEX` with ID `KEYNEST_VAULT_KEY_ID`) encrypts every user's items. `VaultService` loads that single key. It does not resolve keys by the ID that envelopes record, and the Manager never uses `rewrap`.
- **No rotation.** Changing the key would mean re-encrypting every item at once.
- **Where the key sits.** It is in plain form in the server environment. Anyone who can read that environment and a database backup can decrypt everything.
- **Nonce limit.** With random 96-bit GCM nonces, NIST SP 800-38D limits one key to 2^32 encryptions. A single key for every write is the worst position against that bound.
- **Prerequisites already in place.** [ADR-0024](ADR-0024-seal-v2-envelope.md) authenticated the envelope key ID, which is the prerequisite for selecting keys by ID.
- **ADR-0025.** [ADR-0025](ADR-0025-vault-rollback-detection.md) (proposed) adds the Keynest state directory and derives its anchor and confirmation keys from "the vault key". This ADR amends that derivation (part 2).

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

  A wrapped data key moved to another user, or relabelled, fails to unwrap. The unwrap path accepts only `mk:` key IDs.
- **Items.** Items are Seal v2 envelopes under the user's data key. The envelope's authenticated key ID is the data key ID. The caller AAD stays item AAD (ADR-0025's item AAD v2 once it lands). The item reader accepts only `dk:` key IDs, plus the legacy key until the legacy floor is raised (part 4).
- **Reading an item.**
  1. Parse the envelope's key ID.
  2. Load that data key **for the item's user** (user ID and data key ID must both match).
  3. Unwrap the data key with the master key named by the wrapped envelope's authenticated key ID.
  4. Open the item.

  An unknown key ID, a data key that belongs to another user, a missing master key and a key ID of the wrong kind are each refused with a fixed error that carries no content.
- **Cache.** Unwrapped data keys are kept in memory only, in a bounded cache keyed by (user ID, data key ID). Entries are evicted after a short idle time and cleared at shutdown. Clearing heap memory is best effort. Keys are never logged.
- **Nonce volume.** Each data key counts its encryptions in its row, and rotates automatically at 2^28 encryptions (owner-confirmed). With random nonces, the collision probability at that point is about 2^-41.
  - A database writer who lowers the counter only delays a rotation; it cannot cause nonce reuse.
  - Every write also updates the counter.
  - Master keys wrap only data keys, so their volume is tiny.
- **No public-key cryptography.** D11 does not apply. A future `KeyProvider` adapter, or a per-user custody or sharing design, that uses public keys must apply D11 in its own ADR.

### 2. Where the master key lives

- **The key file (default).** The master keys live in `keyring/keyring.v1`, in the Keynest state directory (ADR-0025). That directory provides:
  - the directory checks;
  - the Docker volume;
  - atomic replacement;
  - the single-instance lock.

  The file holds:
  - a format version;
  - an **operation counter**, which increases with every keyring operation;
  - the date of the last confirmed backup (part 3);
  - the master keys, each with its ID, state (`pending`, `active`, `retiring`, `retired`, `legacy`), creation time and key bytes.

  There is always exactly one **pending** master key: the key the next rotation will activate. It is generated when the keyring is created and again after every rotation, so every backup of the state directory already contains the key the next rotation will use.

  A SHA-256 checksum detects corruption. A bad checksum refuses startup and never regenerates the file. An attacker who can write to the state directory remains out of scope, as in ADR-0025. The file has mode `0600`.
- **New installations.** When there is no keyring file, no vault rows and no `user_data_keys` rows, the first start generates the first master key and writes the keyring file. There is no setup.
- **New installation with an environment key.** If `KEYNEST_VAULT_KEY_HEX` is set on a new installation (Compose sets the demo key), it is imported as the legacy key but never used for writes, which use data keys from the start. Because nothing refers to it, the operator can raise the legacy floor at once. It is then removed after the retention period.
- **Missing keyring, existing data: fail closed.** If the keyring file is missing while `user_data_keys` rows exist, or any item envelope names a `dk:` key, startup refuses. It does not generate a new master key, even when `KEYNEST_VAULT_KEY_HEX` is still set. The operator restores the keyring backup (part 5). Vault rows with no keyring file, no environment key and no `user_data_keys` rows also refuse startup.
- **Unlock at startup (opt-in, D5).** With `keynest.keyring.unlock=passphrase`, the keyring file is stored as a Seal v2 envelope under a key derived with Argon2id from an operator unlock secret. The secret is read once at startup from `KEYNEST_KEYRING_UNLOCK_FILE`, for example a container secret. A terminal prompt is offered only when one is attached.
  - The keyring file at rest is then useless without the secret.
  - The secret file itself must not live on the same disk as the state directory backup. The operator page explains this.
  - Every restart needs the secret, and losing the secret loses the vault.
  - Parameters, AAD and how to switch between modes are questions below.
- **External key services** (for example a cloud KMS or HashiCorp Vault Transit) come later, behind a narrow `KeyProvider` interface: wrap, unwrap, list, rotate. They need their own ADR.
- **Amending ADR-0025.** The anchor keys and the confirmation-code key move from "the vault key" to the active master key.
  - **If ADR-0025 lands first:** its keys derive from the legacy environment key. When the keyring is created, the legacy key is treated as a retiring key for anchor verification. Each user's log is compacted under the master key, starting from the verified in-memory anchor state as in ADR-0025 compaction, so a database rollback cannot become trusted on the way.
  - **If this ADR lands first:** ADR-0025 derives from the master key from the start.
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
3. Re-sign the anchor logs (part 2).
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

**One-time codes.** Each code is an HMAC-SHA-256 under a key derived from the active master key, with an HKDF label per action:
- `keynest-keyring/v1/rotate`;
- `keynest-keyring/v1/rotate-data-keys`;
- `keynest-keyring/v1/rotate-unbacked` (the acknowledgement that a manual rotation activates a key no confirmed backup contains);
- `keynest-keyring/v1/backup-confirmed`;
- `keynest-keyring/v1/compromise`.

The MAC input is the action's scope (all users, or one user ID) and the keyring's operation counter. A code is shown as at least 80 bits.

- To get a code, the operator starts once with `keynest.keyring.<action>=request` (plus `keynest.keyring.scope=<userId>` for one user). The start prints the code and stops.
- The next start with `keynest.keyring.<action>=<code>` performs the action and increases the operation counter.
- A code left set in the configuration therefore no longer matches, and refuses startup.
- A code for one action or scope never works for another.
- A database writer sees none of the inputs that matter and does not know the key.
- **Where codes are printed.** Printing codes (here and in ADR-0025) to the API log needs a recorded exception in `AGENTS.md`, like the first-owner setup token, or a separate output channel. That is decided before implementation.

**Data key rotation.**
- A data key rotates automatically at the 2^28 threshold, or by code for one user or all users.
- It re-encrypts that user's items under a new data key through the ADR-0024 migration mechanism: restart-safe progress, the owner lock, and failures counted and retried.
- The old data key stays `retiring` until no item envelope's authenticated key ID refers to it. It is then deleted.

**Compromise procedure.** This is used when a master key may have leaked. The `compromise` code:
1. rotates the master key;
2. rotates **every** data key, which reseals every item;
3. removes the compromised key's bytes from the current keyring file, with no retention period, as soon as the check before retirement passes.

Database backups taken before the procedure then need a keyring backup from their own time to be restored, and that keyring backup contains the compromised key.

The operator page lists this as the only response to a suspected leak. It also says what remains exposed: database backups and state-directory backups taken before the procedure.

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
  - When ADR-0025 is implemented, this pass also moves items to item AAD v2, so items are resealed once. The exact order with the three floors is a question below.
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
- **Restoring a keyring backup** is the reverse operation. Its rules are a question below.
- **Restoring a database backup.** This follows the ADR-0025 procedure (re-anchor with the code). Data keys unwrap as long as their master key is still in the keyring, which retention covers. A database from before the migration also needs the legacy floor lowered and the migration run again, as in the ADR-0024 procedure.
- **Portable `.keynest` exports** (ADR-0012) are unaffected: they are encrypted with the owner's passphrase, not server keys.

### 6. Rotation drill

The roadmap's drill is a test with real API starts:
1. create items;
2. back up the database and the keyring;
3. confirm the backup;
4. rotate the master key;
5. rotate a data key;
6. restore the older database backup;
7. re-anchor;
8. reveal every item.

A rollback variant restores the keyring backup as well. The drill runs in CI, like the ADR-0024 rehearsal, and the operator page repeats it as a manual drill.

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
- **Threat model changes, which acceptance must record.**
  - The default mode puts the master key in **durable storage** (the key file), and in its backups. That contradicts security objective 1 ("vault keys never appear in durable storage") and the asset row "Vault key and demo key: runtime configuration/process memory; never database state". Both must be reworded.
  - This exposure is different from today's, not clearly smaller: today the key is in the environment; by default it would be in a file and its backups.
  - Unlock at startup moves the secret elsewhere and reduces the exposure at rest, but only if the unlock secret is kept apart from the state directory.
  - T08 (demo key) and T12 (data loss, now including keyring loss) change too.
- **Residual risks.**
  - Anyone who can read the state directory, or its backup, and the database can decrypt everything in the default mode.
  - Retired keys kept for the retention period still decrypt older database backups. That is intended for recovery; the compromise procedure skips retention.
  - Key bytes removed from the current file can survive in disk blocks, snapshots and earlier backups.
  - A single API instance writes the keyring, as with ADR-0025, until a shared store exists (E3).

## Alternatives considered

- **Flat keyring, without per-user keys.** Every rotation would re-encrypt every item. The owner chose per-user data keys.
- **Unlock at startup as the default.** Stronger at rest, but every restart needs a person or an injected secret. The owner chose the automatic key file as the default.
- **Keep the key in the environment.** Kept only as a legacy path until migration.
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
   - Cache tests: keyed by user and data key, bounded, evicted, nothing logged.
2. **Keyring file.**
   - Generation on a new installation.
   - Fail-closed refusal when the file is missing while `user_data_keys` rows exist, even with the environment key set.
   - A bad checksum refuses startup and never regenerates.
   - Permissions and atomic replacement.
   - Unlock at startup with a correct, wrong or missing secret.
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
     - a code for the wrong action or scope.
   - Data key rotation at the threshold and by code.
   - The pending key is present in every keyring, activated by rotation and regenerated after it.
   - The sweep re-wraps restored rows, and removal waits while anything still refers to a key.
   - The compromise procedure, with immediate removal of the old key.
4. **Migration.**
   - Legacy import on upgrade.
   - Writes before and after migration is enabled.
   - The v2 requirement.
   - Combined resealing with the ADR-0025 item AAD v2 pass.
   - Restart and concurrency.
   - The legacy floor at startup and on reads.
   - The environment key is no longer read once the floor is raised.
   - A demo-marked key is refused under `prod`.
5. **Backups.**
   - The keyring backup: no overwrite, mode `0600`, no symlinks, refused when left set.
   - Restoring the keyring backup, and refusing a wrong passphrase.
   - The rotation drill and its rollback variant in CI.
6. **Docs.**
   - Operator page for keys: what to back up and why, refreshing the backup after each rotation, default and unlock modes, schedule, backup gate and retention, the compromise procedure, upgrade and migration, the drill.
   - Threat model updates: security objective 1, the key asset row, T05, T08, T12.
   - A database-migrations entry for the new table.

## Questions to settle before acceptance

Restoring the keyring must be settled before acceptance; the rest can be settled during implementation review.

- **Keyring restore.** Restoring a keyring backup also rolls back the operation counter, which would make codes already used valid again. The restore must move the counter forward past both values. The restore must also **merge** keys and never drop a key that rows or anchors still reference. The restore code cannot depend on the active master key when the keyring is lost, which is the main reason to restore. Proposal: derive the code from the backup's passphrase-derived key. Also define how, in the rollback variant, anchors signed under a newer master key are handled.
- **Unlock at startup.**
  - Minimum Argon2id parameters, for example the ADR-0012 floor.
  - The keyring envelope's AAD, binding a label, the format version and the KDF parameters.
  - Changing the unlock secret.
  - Switching between the default and unlock modes.
- **Keyring backup passphrase.** Strength rules and KDF parameters, and guidance on removing the passphrase file after use.
- **Migration order with three floors.** ADR-0024's Seal format, ADR-0025's AAD and this ADR's legacy key. Fix the order so items are resealed once, whichever ADR lands first.
- **Backup confirmation.** Is a confirmation per rotation enough, or should Keynest also offer an automatic encrypted keyring backup to a configured second location?
