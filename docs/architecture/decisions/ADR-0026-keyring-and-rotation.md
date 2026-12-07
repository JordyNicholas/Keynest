# ADR 0026 — Keyring, per-user data keys and rotation

## Status

**Proposed** — December 7, 2026 (America/Sao_Paulo), #456. This ADR is not accepted, and nothing in it is implemented or approved by inference. Acceptance needs a recorded maintainer decision on the PR that changes this status. Implementation then goes through focused major PRs, each carrying the evidence listed below.

The owner decided on December 7, 2026 ([roadmap §7](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions), D14), answering the maintainer's questions:
- **A. Per-user data keys under a master key:** "Yes."
- **B. Default storage of the master key:** "An automatic key file in Keynest folder." Unlock at startup (D5) remains an option the operator can turn on.
- **C. External key services** (cloud KMS, HashiCorp Vault): "later."
- **D. Rotation:** "on schedule too. Default cron job set to each 6 months."

## Context

- **One key for everything.** Today one server-wide vault key, `KEYNEST_VAULT_KEY_HEX` with its ID `KEYNEST_VAULT_KEY_ID`, encrypts every user's items. `VaultService` loads that single key. It does not resolve keys by the ID that envelopes record, and the Manager never uses `rewrap`.
- **No rotation.** Nothing can rotate the key. Changing it would mean re-encrypting every item at once, and an operator who suspects the key leaked has no way to retire it.
- **The key sits in plain form** in the server environment. Anyone who can read that environment and a database backup can decrypt everything.
- **Nonce limits.** With random 96-bit GCM nonces, NIST SP 800-38D limits one key to 2^32 encryptions. One key for every write is the worst way to approach that bound.
- **New dependencies on the key.** [ADR-0024](ADR-0024-seal-v2-envelope.md) made the envelope key ID authenticated, which is the prerequisite for selecting keys by ID. [ADR-0025](ADR-0025-vault-rollback-detection.md) (proposed) adds the Keynest state directory and derives its anchor keys from the vault key.

## Decision

### 1. Key hierarchy

- **Master key.** The installation has one active 256-bit master key, plus retiring master keys during a rotation. Master keys only wrap data keys. They never encrypt an item.
- **Per-user data keys.** Every user has one active 256-bit data key, which encrypts that user's items.
  - Data keys are stored in the database, in a new table `user_data_keys`, wrapped by a master key.
  - Each row holds: user ID, data key ID, the wrapped key, the wrapping master key's ID, the state (`active` or `retiring`), and timestamps.
- **Wrapping.** A data key is wrapped as a Seal v2 envelope (suite `0x0001`) under the master key. The envelope's authenticated key ID names the master key. The caller AAD is:

  ```
  "keynest:user-data-key" || 0x01 || userId (16) || dataKeyId (16)
  ```

  A wrapped data key moved to another user, or relabelled, therefore fails to unwrap.
- **Items.** Items are Seal v2 envelopes under the user's data key. The envelope's authenticated key ID is `dk:` followed by the data key ID. The caller AAD stays item AAD (ADR-0025's item AAD v2 once it lands).
- **Reading an item.**
  1. Parse the envelope's key ID.
  2. Look up that data key **for the item's user**: the user ID and the data key ID must both match.
  3. Unwrap the data key with the master key its wrapping names.
  4. Open the item.

  An unknown key ID, a data key belonging to another user, or a master key that is missing from the keyring are each refused with a fixed error that carries no content.
- **Caching.** Unwrapped data keys are kept in memory only, in a bounded cache. They are evicted after a short idle time, cleared when the process shuts down, and never logged.
- **Nonce volume.**
  - Each data key counts its encryptions in its row. A data key rotates automatically after 2^28 encryptions, far inside the 2^32 bound.
  - Master keys wrap only data keys, so their volume is tiny.
  - A database writer who lowers the counter can only delay a rotation, not cause nonce reuse: nonces are random, and the 2^32 bound has a wide margin.
- **No public-key cryptography.** D11 does not apply. A future per-user custody or sharing design that uses public keys must follow D11 in its own ADR.

### 2. Where the master key lives

- **Default: an automatic key file.** The file is `keyring/keyring.v1` in the Keynest state directory (ADR-0025), which provides the directory checks, the Docker volume, atomic replacement and the single-instance lock.
  - It holds a format version and the list of master keys, each with its ID, state (`active`, `retiring` or `retired`), creation time and key bytes.
  - A SHA-256 checksum detects corruption. It does not protect against an attacker who can write to the state directory; that attacker is outside the threat model, as in ADR-0025.
  - The file is created with mode `0600`.
- **New installations** (no keyring file and no vault rows): the first start generates the first master key and writes the keyring file. No setup is needed.
- **Optional unlock at startup (D5).** With `keynest.keyring.unlock=passphrase`, the keyring file is stored encrypted.
  - The key comes from an operator unlock secret through Argon2id, with parameters recorded in the file. The keyring file is then a Seal v2 envelope under that derived key.
  - The secret is read once at startup, from `KEYNEST_KEYRING_UNLOCK_FILE` (for example a container secret) or from an interactive prompt.
  - Nothing usable sits at rest. The cost: every restart needs the secret, and losing it loses the vault.
  - It is off by default, and the operator page explains the trade-off.
- **External key services** (cloud KMS, HashiCorp Vault Transit) come later, behind a `KeyProvider` interface that this design keeps narrow: wrap, unwrap, list, rotate. They need their own ADR.
- **Anchor keys.** ADR-0025's anchor keys are derived from the active master key instead of the old vault key.
  - A master key rotation re-signs every user's anchor log under the new key. That uses the same per-user compaction step, under the writer lock, during the rotation.
  - Verification accepts records under a retiring master key until its user's log has been compacted.

### 3. Rotation

**Master key rotation.**
1. Add a new master key as `active`, and mark the previous one `retiring`. The keyring file is written atomically.
2. Re-wrap every data key under the new master key, in bounded batches. Each batch is a database transaction. Progress lives in the rows (each row's `master_key_id`), so a restart resumes the rotation.
3. Re-sign the anchor logs (part 2).
4. When no data key and no anchor log refers to the retiring key, mark it `retired`.

Items are not re-encrypted.

**Retired keys stay in the keyring file** for a retention period, `keynest.keyring.retired-retention`, default 12 months (two scheduled rotations). During that period an older database backup can still be restored, because its data keys are wrapped by a retired key. After the period the key bytes are erased from the file, and only its ID and dates remain. The operator page states plainly that database backups older than the retention period then need a keyring backup from their time (part 5).

**Triggers:**
- **Scheduled.** The cron expression `keynest.keyring.rotation.cron`, in server time, defaults to every six months: `0 0 4 1 1,7 *`, which is 04:00 on January 1 and July 1. Setting it to `-` disables scheduled rotation. A scheduled rotation needs no confirmation, because the owner chose a schedule. It records a security event, and the log reminds the operator to back up the state directory.
- **Manual.** The operator starts once with `keynest.keyring.rotate=<code>`. A first start with `keynest.keyring.rotate=request` prints the one-time code. The code is an HMAC-SHA-256 of the current keyring state under a key derived from the active master key, at least 80 bits, as in ADR-0025. A wrong code, or a code left set after the rotation finished, refuses startup.

**Data key rotation.**
- A data key rotates automatically at the 2^28-encryption threshold, or manually for one user or for all users with the same code mechanism (`keynest.keyring.rotate-data-keys=<code>`).
- It re-encrypts that user's items under the new data key, through the ADR-0024 migration mechanism: restart-safe progress, the owner lock, and failures counted and retried.
- The old data key stays `retiring` until no item refers to it, then is deleted.

### 4. Migrating from the server-wide key

- **First start of an upgraded installation** (vault rows, `KEYNEST_VAULT_KEY_HEX` set, no keyring file):
  - the API generates a master key and writes the keyring file, as for a new installation;
  - it imports the environment key into the keyring as a **legacy key**, with its existing ID (for example `vault-v1`) and state `legacy`, used for reading only;
  - it logs that the environment key can be removed after migration (step 3).

  No item is touched at startup.
- **Migration.**
  - With `keynest.keyring.migration.enabled=true`, each user gets a data key, and the user's items are resealed from the legacy key to their data key.
  - This uses the ADR-0024 migration mechanism and can run as the same pass that ADR-0025 uses to move items to item AAD v2, so items are resealed once, not twice.
  - The migration needs `keynest.vault.seal-format=v2`, because items under data keys are Seal v2 envelopes.
- **Legacy floor.** Once no item refers to the legacy key, the operator can set `keynest.keyring.legacy-floor=refuse`. Reads then refuse the legacy key. Startup refuses that setting while items still refer to the legacy key, and the API stops reading `KEYNEST_VAULT_KEY_HEX`. The operator removes the environment variable, and the legacy key is erased after the retention period.
- **The demo key** (`KEYNEST_ALLOW_DEMO_VAULT_KEY`, development only) is imported the same way. The packaged demo then works without it on later starts.

### 5. Backups

A database backup without the keyring is unusable, and a lost keyring cannot be recovered. The operator page says this first.

- **What to back up.** The state directory (keyring and anchor) and the database are backed up separately, never together in one archive. Each needs the same care as a password, and the state directory backup is needed to restore the database.
- **Keyring backup command.** `keynest.keyring.backup=<path>` writes a copy of the keyring encrypted under an operator passphrase. It uses Argon2id and Seal v2, with the passphrase read from `KEYNEST_KEYRING_BACKUP_PASSPHRASE_FILE`. Operators can keep this copy offline. Restoring it is the reverse command, confirmed with a one-time code.
- **Restoring a database backup.** This follows the ADR-0025 procedure (re-anchor with the code). Its data keys unwrap as long as their master key is still in the keyring, which the retention period covers.
- **Portable `.keynest` exports** (ADR-0012) are unaffected. They are encrypted with the owner's passphrase, not with server keys.

### 6. Rotation drill

The rotation drill from the roadmap is a test with real API starts:
1. create items;
2. back up the database and the keyring;
3. rotate the master key;
4. rotate a data key;
5. restore the older database backup;
6. re-anchor;
7. reveal every item.

Its rollback variant restores the keyring backup as well. It runs in CI like the ADR-0024 rehearsal, and the operator page repeats it as a manual drill.

## Consequences

- **Benefits.**
  - The key no longer has to sit in plain form in the environment.
  - A master key rotation is cheap: it re-wraps data keys and re-encrypts no item.
  - A leaked master key can be retired.
  - Nonce use is spread over per-user data keys.
  - Teams, sharing and per-user custody can build on per-user data keys.
  - New installations need no key setup.
- **Costs.**
  - A new table, a keyring file and a resealing migration for existing installations.
  - Two scheduled jobs: rotation, plus the anchor compaction from ADR-0025.
  - A bounded in-memory cache of unwrapped data keys.
  - The keyring file becomes the most important file to back up. Its loss means losing the vault.
- **Residual risks.**
  - With the default key file, anyone who can read the state directory and the database can decrypt everything. That is better than today, where the environment and a database backup are enough, but it is not zero. Unlock at startup closes it, at the cost of manual restarts.
  - Retired keys kept for the retention period still decrypt older database backups. That is intended for recovery, and the retention period can be shortened.
  - A single API instance writes the keyring, as with ADR-0025, until a shared store exists (E3).

## Alternatives considered

- **A flat keyring with one key list and no per-user keys.** Simpler, but every rotation re-encrypts every item, and nonce use stays concentrated. The owner chose per-user data keys.
- **Unlock at startup as the default.** Strongest at rest, but every restart needs a person or an injected secret. The owner chose the automatic key file as default. Unlock at startup stays an option.
- **Keep the key in the environment.** Kept only as a legacy reading path during migration.
- **External key services now.** Strong, but every self-hosted installation would depend on another service. Deferred by the owner. The `KeyProvider` interface keeps the door open.
- **Per-item keys.** The finest grain, but they add a stored key per item for little benefit over per-user keys at Keynest's scale.

## Required evidence before an implementation is accepted

1. **Hierarchy.**
   - Known-answer vectors for data-key wrapping from an independent generator.
   - Negative tests: a wrapped data key moved to another user, a relabelled data key ID, an item envelope naming another user's data key, an unknown master key, and a missing keyring file while rows exist. Each fails with a fixed error.
   - Cache tests: bounded size, eviction, nothing logged.
2. **Keyring file.**
   - Generation on a new installation.
   - File permissions and atomic replacement.
   - Detection of a bad checksum.
   - Unlock at startup with a correct secret, a wrong secret and a missing secret.
   - Argon2id parameters are recorded and enforced.
3. **Rotation.**
   - Master rotation is restart-safe mid-batch, and items are not re-encrypted.
   - Anchor logs are re-signed.
   - Retirement waits until nothing refers to the key, and the retention period erases key bytes.
   - The scheduled trigger follows the cron expression and can be disabled.
   - The manual code: correct, wrong, and left set.
   - Data key rotation at the threshold and by command.
4. **Migration.**
   - Legacy import on upgrade.
   - Combined resealing with the ADR-0025 item AAD v2 pass.
   - Restart and concurrency tests.
   - The legacy floor refuses at startup while items are pending, and refuses legacy reads once raised.
   - The environment key is no longer read after the floor is raised.
5. **Backups.**
   - The keyring backup and its restore round-trip.
   - A wrong passphrase is refused.
   - The rotation drill (part 6) passes in CI, including its rollback variant.
6. **Docs.**
   - The operator page for keys: what to back up and why, default and unlock modes, rotation schedule and retention, upgrade and migration steps, the drill.
   - Threat model updates: T05 and the key-custody entries.
   - The database-migrations page for the new table.

## Questions to settle before acceptance

- **Retention period.** Is 12 months for retired master keys the right default, so that database backups from the last two rotation cycles stay restorable? Or should it follow the operator's backup retention?
- **Data key threshold.** Is 2^28 encryptions per data key the right automatic rotation threshold? In practice one user rarely writes more than a few thousand times.
- **Scheduled rotation.** Should a scheduled rotation be skipped, with a warning, when the state directory has not been backed up since the last rotation? Keynest cannot see backups, so this would need an operator acknowledgement after each backup.
