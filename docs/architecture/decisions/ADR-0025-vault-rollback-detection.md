# ADR 0025 — Vault rollback detection: item generations and an operator-held anchor

## Status

**Accepted** — December 13, 2026 (America/Sao_Paulo), #453, owner decision D22 ([roadmap §7](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions)). Proposed on December 7, 2026. Acceptance fixes the design below; it is not evidence of implementation. Implementation goes through focused major PRs (M-b) in the build order of part 6. Each carries the evidence listed below, and each needs the owner's yes before it merges (D17). Progress: the per-user anchor log (#505); the write order with reconciliation and the comparison of every row at startup (#506); the checks at read (#507); confirmation codes with re-anchoring and the first anchor of existing installations (#508); compaction (#509); ADR-0026's anchor steps, re-signing during rotation, the retirement check on logs, step 7 of the rotation drill and the anchor counts in a keyring restore (#510); and the default with the operator rehearsal (this change). The first slice is complete: the anchor is on by default whenever the keyring is on. The second slice: item AAD v2 with the item AAD floor (#515), then the browser check (this change).

**Owner decision, December 13, 2026 (D22).** Asked whether to accept this ADR as it stands after D21, the owner answered: "Accept".

The Keynest state directory rules in part 2 (location and defaults, startup checks, owner-only permissions, the single-writer lock and atomic replacement) were accepted on December 11, 2026 through [ADR-0026](ADR-0026-keyring-and-rotation.md) (D18), which relies on them. The rest was accepted with D22.

**Readiness revision, December 12, 2026 (#453).** ADR-0026 was accepted and its first slice merged before this ADR, so this revision brings in what that acceptance already settled for the anchor. The status stayed **Proposed** in that revision.
- The anchor and confirmation keys derive from the keyring's active master key, and each log names that key (part 2).
- Confirmation codes go to an owner-only file in the state directory and never to the API log, as D18 decided for keyring codes (part 4).
- The AAD v2 migration, the floors and the database-backup procedure follow ADR-0026's single migration pass, floor order and restore steps (parts 2 and 4).
- Restoring the state directory from a file backup rolls the anchor back too, which startup reports like any rollback (part 4).

The four questions this revision left open were settled by the owner the same day (D21, below).

**Owner decisions, December 12, 2026 (D21).** The maintainer put four questions with a suggestion each, and the owner answered: "Agree with all four". So:
1. **The keyring's second slice does not wait for this ADR.** Scheduled rotation, unlock at startup, the compromise procedure and data key rotation by code go ahead now. Only the anchor steps of ADR-0026 (re-signing logs during rotation, the retirement check on logs, step 7 of the rotation drill and the anchor counts in a keyring restore) land with the anchor.
2. **The anchor follows the keyring.** With the keyring switched off, the anchor is off too, and the startup log says that rollback detection is off (part 2).
3. **Build order.** The anchor is built first. Item AAD v2 and the browser check follow together as a second slice (Build order, below).
4. **The browser check is on for every account,** with no setting (part 3).

The owner then accepted this ADR (D22).

The owner set the direction on December 7, 2026 ([roadmap §7](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions), D13).

First set of decisions:
- the operator-held anchor belongs in M2, because hardening security is a priority;
- the initial setup should be as simple as possible, while every security topic is covered and the setup design is explicit and easy to understand;
- Keynest gets a dedicated file location and a safe way to store this state.

Later the same day, the owner settled the design questions:
- **On by default.** New installations need no setup. Existing installations confirm a one-time code once. Runs outside Docker get a default state folder.
- **Configurable compaction schedule.** Anchor files are compacted on a configurable schedule with a default value. Recording stays immediate.
- **Per-user level now.** Asked whether the administrator level should be the installation operator now or per-company administrators, the owner answered: "We can address this later. Let's consider Keynest's user config as of now." The owner also said the administrator level was part of the idea from the start. This ADR reads that as: anchor files per user now, and an administrator or company level designed later with those features. The per-user append-only log format below is the maintainer's design for that level. The compaction schedule is an operator setting, because Keynest has no per-user or administrator settings for it today.
- **Item AAD v2.** The generation is sealed into the encryption, which means a second reseal migration.
- **Item details are covered.** The anchor also covers item details, including the creation and last-update dates.

## Context

[ADR-0024](ADR-0024-seal-v2-envelope.md) authenticates the Seal header. With its migration and format floor, it closes envelope substitution across items and across formats. One case stays open (threat model T05): **same-format rollback**.

- **The attack.** A database writer replaces an item's envelope, or its details, with an **older copy of the same item**, for example from a database backup or an earlier row snapshot. The old envelope still authenticates: same key, same item AAD, same format. The Manager shows the old password or details, and nothing notices. The writer controls every column of the row, including any version or counter column.
- **Why it matters.**
  - It can silently bring back a password the owner rotated after a compromise.
  - It can restore an old URL or username.
  - It can undo a change the owner relies on.
  - It needs no key, only write access to the database or its backups.
- **Why the database cannot detect it alone.** Any counter, digest or log kept only in the database can be rolled back together with the row. Detection needs state that the database writer cannot rewind. That state lives outside the database, under the operator's control.
- **Out of scope.** If the database and that outside state are rolled back together, the server alone cannot detect it. Only a party that remembers what it saw can, such as the owner's browser (part 3).

## Decision

### 1. Item generation, authenticated by item AAD v2

- **The counter.** Every vault row gets a `generation`, a 64-bit counter starting at 1.
  - It increments in the same transaction as every write that seals a new envelope: a password change, a native-restore overwrite, or a migration reseal.
  - Detail-only edits do not change the envelope, so they do not change the generation. Part 2 covers them through the details digest.
- **Item AAD v2.** The generation joins the caller AAD:

  ```
  "keynest:vault-item" || 0x02 || userId (16) || itemId (16) || policyIdLen (4, BE) || policyId || generation (8, BE)
  ```

  `aad_version = 2` marks such rows. Seal v2 itself does not change: the generation lives in the caller AAD, not in the envelope header.
- **What item AAD v2 adds, and what it does not.**
  - It is **not** a rollback defence on its own. A database writer who puts back an old envelope also puts back the old generation and `aad_version`, so the old row opens.
  - What it adds: the generation is **authenticated**. A reveal proves which generation the envelope was sealed for, so a writer cannot raise the generation column to hide a rollback from the browser check (part 3).
  - Crash recovery does not depend on it. The anchor's pending records handle that (part 2).
- **Migration and floor.**
  - Rows move to item AAD v2 through the ADR-0024 migration mechanism, which brings restart-safe progress, the owner lock, and failures counted and retried.
  - That mechanism needs `keynest.vault.seal-format=v2`, because it reseals as Seal v2.
  - It must learn that AAD v2 is now the target. Today it treats every `aad_version` other than 1 as pending, and it must never downgrade a row.
  - A separate operator setting, `keynest.vault.aad-floor=v2`, then refuses rows with a lower AAD version. Without this floor, a writer could set `aad_version = 1` and put back an envelope from before the migration.
  - Like the ADR-0024 format floor, startup is refused while rows are still pending.
  - Both floors are operator configuration, so a database writer cannot lower them.
- **As built (second slice, first part).** Every Seal v2 write (create, password update, restore, migration and data key reseal) seals under item AAD v2 for the generation the row will have, and the write is refused if the row's generation does not match. Seal v1 writes stay on item AAD v1, so the v1 writer keeps rows readable by older builds. The migration's target is Seal v2 on item AAD v2, and a row on item AAD v2 is never rewritten lower. `keynest.vault.aad-floor` (`v1` by default) requires `keynest.vault.seal-floor=v2`; with `v2`, every read refuses a row recorded below item AAD v2, and startup refuses while such rows exist. The Seal floor's startup check no longer waits for item AAD v2, so an installation that raised it with an earlier release still starts. Known answers come from `scripts/generate-item-aad-v2-vectors.py`. The browser check (part 3) follows separately.

### 2. The Keynest state directory and the anchor

**The state directory.** This is Keynest's one dedicated, explicit location for security state that must not live in the database. It is set with `keynest.state-dir` (environment variable `KEYNEST_STATE_DIR`).

- **Defaults, so that new installations need no setup.**
  - Docker: `/var/lib/keynest/state`. The API image creates it owned by its user (uid 10001) with mode `0700`. The Compose files mount it as a named volume of its own, `keynest_state`, separate from `keynest_pg`. Docker copies the image's ownership into a new named volume on first mount. A database backup never contains the volume, and the container root file system stays read-only.
  - Runs outside Docker with a persistent database: `~/.keynest/state`. It is created with mode `0700` if it is missing.
  - Runs with the in-memory H2 database (the default development setup, recognised by a `jdbc:h2:mem:` URL): a temporary directory, because the database itself does not survive a restart. It is created with an unpredictable name and owner-only permissions (`Files.createTempDirectory`). Removal on exit is best effort; nothing removes it after a crash. If this check ever misfires on a persistent database, the next start fails closed and asks for a code.
  - Bind mounts: the operator page gives the commands to create the directory as uid 10001 with mode `0700`.
- **Startup checks.** A failed check refuses startup and names which check failed.
  - The directory exists, or can be created at a default location.
  - It is owned by the API's user.
  - On POSIX file systems, it has no group or other permissions.
  - Non-POSIX file systems, such as Windows and some network file systems, are refused in the first version.
  - Best-effort only: the path is not inside a database data directory the API can see. When PostgreSQL runs elsewhere, the operator page covers this instead.
- **One writer.** At startup the API takes an operating-system advisory lock on `state.lock` (`FileChannel.tryLock`). The lock is released when the process dies, so a killed container leaves no stale lock. A second instance against the same directory refuses to start. The operator page documents two consequences:
  - deployments stop the old instance before starting the new one (`Recreate`);
  - NFS and other shared network file systems are not supported.
- **What it holds.**
  - The anchor (this ADR).
  - Possibly other security state later, such as a keyring or an unseal-at-boot artifact. That is decided in the keyring ADR (D5), not here.
  - Each kind of file gets its own subdirectory and format version.
- **How files are written.** No secret is ever logged. File replacement is atomic: write a temporary file, `fsync` it, rename it, then `fsync` the directory. A partial temporary file is never read as state.

**The anchor: one append-only log per user.** Each user has one log, `anchor/users/<userId>.log`. Each record holds:
- a sequence number;
- the item ID;
- the record kind: `pending`, `commit`, `abort` or `delete`;
- the item's envelope generation and a SHA-256 digest of its envelope bytes;
- a SHA-256 **details digest** over a canonical encoding of the item's details. These are label, username, URL, policy ID, expiry, last rotation, reminder days, AAD version, the creation date and the last-update date.
  - Timestamps are encoded as UTC microseconds, the precision PostgreSQL stores, and the digest is computed from the values as persisted. A value read back therefore matches the value written.
  - The owning user is covered indirectly: a row moved to another user is an unknown row in that user's log.
  - `seal_version` is derived from the envelope, so the envelope digest covers it.
  - Out of scope: the account password policy and the expiry-notification outbox.

Records are chained. Each record carries `HMAC-SHA-256(userKey, previousMac || record)`.
- **Keys.** `userKey` is derived with HKDF-SHA-256 from the keyring's **active master key** ([ADR-0026](ADR-0026-keyring-and-rotation.md) part 2, which landed first), with salt `keynest-state/v1` and info `keynest-anchor/v1/user` followed by the user ID as 16 bytes.
  - **Each log names its key.** Every snapshot record, and the first record of a new log, carries the ID of the master key its keys derive from. Verification looks that key up in the keyring. A log whose key the keyring lacks is reported as an `unverifiable log` (ADR-0026 part 5), and only a re-anchor (part 4) rebuilds it.
  - **Re-signing, as built.** A master key rotation, scheduled or by code, and the compromise procedure rewrite every log that names another key as one snapshot under the new active key (`AnchorLog.resignAll` at startup, before the anchor loads its logs; through the running anchor, taking the writer lock for one user at a time, for a scheduled rotation). A log that cannot be re-signed keeps the key it names retiring, with its bytes, and a later start or rotation tries again. A log whose first record cannot be read, or that the state directory refuses, stops the start before any key changes, so no key loses its bytes while such a log might name it. Re-signing keeps a log's records as they are: after a leak, records forged with the leaked key would be carried over, as the operator page says. Only while the anchor is on: with it off, logs are neither re-signed nor counted, so a log under a key that later loses its bytes is unverifiable when the anchor is turned back on, and a re-anchor rebuilds it.
  - **Rotation.** A master key rotation re-signs every log from the verified in-memory anchor state (ADR-0026 part 3, step 3). A retiring master key is not retired, and its bytes are not removed, while any log still names it.
  - Using the master key both to wrap data keys (AES-GCM) and as HKDF input is acceptable: the two are unrelated primitives with no known cross-use attack, and HKDF's info labels separate the derived keys.
  - **Keyring switched off (D21).** With `keynest.keyring.enabled=false` (ADR-0026 part 2) there is no master key and no state directory, so the anchor is off too: such hosts have no persistent disk to keep it on. The startup log says that rollback detection is off along with the keyring. Setting `keynest.vault.anchor.enabled=true` explicitly while the keyring is off refuses startup with a fixed message, so the two settings never silently disagree.
- **No public-key cryptography.** D11 does not apply.

A user's **current anchor** is the result of replaying that user's log in order. Per-user logs keep files small, and compaction works user by user. An administrator- or company-level summary over these logs is out of scope here. It is designed together with the administrator features the owner planned from the start.

Records are length-framed. Appends never rewrite the file; they `fsync` the log, so recording is immediate and leaves no unprotected window.

**Torn appends and truncation.** An append is not atomic, so a crash can leave an incomplete final record. At startup, an incomplete final record is discarded. That is safe because of what each kind of record means:
- a torn `pending` record means its commit never happened, because the pending record is `fsync`ed before the commit;
- a torn `commit` or `abort` leaves a pending record that reconciliation resolves.

A complete record with a bad MAC is tampering, and startup refuses.

The chain itself does not detect a cleanly cut-off tail, because nothing commits to the last record. A truncated log replays to an older anchor, and that shows up as rows that are newer than the anchor. Cutting the log needs write access to the state directory, which is outside the threat model (see Residual risks).

**Compaction on a configurable schedule.** Logs only grow. Compaction replaces a user's log with one snapshot record of that user's current anchor, followed by a fresh chain, using the atomic file replacement above. It runs:
- on the schedule `keynest.vault.anchor.compaction.cron`, a Spring 6-field cron expression (seconds first, the format ADR-0026 uses) in server time, defaulting to nightly at 03:30 (`0 30 3 * * *`);
- and only for logs that have grown past `keynest.vault.anchor.compaction.min-records` (default 1000).

The schedule decides only when files are tidied. It never delays recording. Compaction takes the writer lock one user at a time, so vault writes are paused only briefly. It never runs at the same time as a key rotation or a migration job (ADR-0026 part 3). It writes the snapshot from the anchor state held in memory, which includes commits whose `commit` append failed, and it never drops a pending record. These are operator settings today. An administrator settings screen can expose them once administrator features exist. As built, `-` turns the schedule off, as for scheduled rotation, and the threshold counts the records after a log's last snapshot. Compaction holds ADR-0026's keyring job lock for its run and waits up to five minutes for a rotation, migration or reseal batch, otherwise skipping the run; inside, a user whose writer lock stays taken for 30 seconds is left for the next run. A log that must be read again (after a failed append) is reloaded first, and one that cannot be read, or whose known commits do not fit it, is left as it is.

**Write order, intent first.** Every write that changes an item's envelope, details or existence takes a process-wide writer lock for vault writes and follows these steps. That covers create, password update, detail edits, delete, native restore (new rows and overwrites), and migration reseals. Future account deletion, which cascades to `vault_items`, will follow it too.

1. Append a `pending` record with the item's next state.
2. Commit the database transaction.
3. Append `commit` if the commit succeeded, or `abort` if it is known to have rolled back. If the outcome is uncertain, append nothing and keep the pending record.

Then the API reports the result. Multi-row writes, such as a restore or a migration batch, append one pending and one commit record per row, with one `fsync` per step for the whole transaction.

- **While running.** Once a commit is known to have succeeded, only the new state is accepted, even if appending `commit` fails. That failure makes the API report the write as uncertain, as browser sessions already do. The process keeps the new state in memory, and the next successful append records it.
- **After a crash between steps 1 and 3.** Startup reconciles each item that has an unresolved pending record. It accepts whichever of the two states the row matches, and appends `commit` or `abort` accordingly. Nothing else is accepted.
- **Residual risk of a crash.** A row found in its old state after a crash cannot be told apart from "the commit never happened". This affects only items that had a write in flight at the crash.

**When it is checked.**
- **On every read of an item:** reveal, export, restore comparison, the duplicate check, and list and detail views for the details digest. The row's generation, envelope digest and details digest must match the user's current anchor. Otherwise the read is refused with a fixed error. A security event records the item ID and the kind of mismatch (older, newer, changed details, unknown row, missing row), never content.
  - In lists, the item appears with a fixed "unavailable" marker instead of its details, and a security event is recorded. The rest of the list is unaffected, and the item is never silently hidden.
  - One mismatched row also blocks the duplicate check, so creating an item with the same username and URL is refused with the same fixed error until the operator acts.
- **At startup:** every log's chain is verified, then every row is compared with its user's anchor. Any mismatch refuses startup and names counts per kind only.
- **A missing log** for a user whose items exist is a mismatch, not a fresh start.

**On by default.** The anchor is on by default (`keynest.vault.anchor.enabled`). It becomes the shipped default once the evidence below exists. As built: the setting is empty by default, which follows the keyring; `false` turns the anchor off, and `true` with the keyring off refuses startup (D21). The rehearsal (evidence §4) is the keyring's upgrade drill (`KeyringRotationDrillTest`), run with both defaults on every change: upgrade, the first code, the migration, a database backup restore, the refusal, the re-anchor, the migration again, the floors and a reveal. The floors it raises are the Seal floor, the item AAD floor and the legacy-key floor.
- **New installation** (an empty vault and no anchor): the anchor starts automatically.
- **Existing installation** (vault rows but no anchor): the first start refuses and issues a one-time confirmation code (part 4). Starting again with that code (part 4) creates the first anchor from the database as it is then. That is the one explicit step that decides what is trusted.
- **Operators who must defer** can set `keynest.vault.anchor.enabled=false`. The operator page explains what that leaves open.
- **Keyring switched off:** the anchor is off as well (part 2, D21).
- **Order for existing installations:**
  1. confirm the first anchor;
  2. later, with `seal-format=v2`, run the AAD v2 migration and raise the AAD floor.

  The anchor does not need item AAD v2 to detect rollback. Item AAD v2 adds authenticated generations for the browser check.
- **One migration pass.** The AAD v2 migration is not a separate job. It joins ADR-0026's single migration pass, which reseals each row once, straight to its target (Seal v2, the user's data key, item AAD v2), and never downgrades. The floors are raised in ADR-0026's order: the Seal floor, then the AAD floor, then the legacy-key floor (ADR-0026 part 4).

### 3. Browser check

**On for every account (D21).** The Web client runs the check for every signed-in account. There is no setting to turn it off or on.

- **What it stores.** The Web client keeps, per account, the highest **revealed** generation it has seen for each item, in the browser's local storage.
  - Revealed generations are authenticated by item AAD v2. Generations in list responses are not, because lists do not decrypt, so the check uses only revealed ones.
  - It stores item IDs and generations only, never labels or secrets.
- **What it does.** When a reveal returns a lower generation, it warns the owner and never auto-repairs.
- **Limits.**
  - Clearing site data clears it.
  - It protects only items already revealed on that device.
  - It is a cheap second signal, and the only one that can notice a rollback of the whole system.
- **As built (second slice, second part).** A reveal returns `generation` only for a row opened under item AAD v2, and `null` otherwise, so the browser never records a generation the decryption did not prove. Manager Web keeps `{itemId: highest generation}` under the local storage key `keynest.revealedGenerations.v1`. Item IDs are random and belong to one account, so the record is per account without naming the account. A reveal that comes back lower, or with no generation for an item the record holds (rows never move below item AAD v2 on their own), shows the password with a warning that stays on the page until dismissed; the record keeps the higher value, so the next reveal warns again. Only the owner's explicit **I’ve checked, keep this version** lowers the record (for example after a deliberate database-backup restore, part 4); that is the owner's decision, not an automatic repair. Tabs share the record through one read and one write, so two reveals at the same instant may keep the lower value. Malformed or planted entries are ignored, a refused write leaves the reveal working, and deleting items from that browser (one at a time or in a batch with a confirmed result) drops their entries, so an item restored later at generation 1 is not flagged there. An item deleted on another device and restored from an export can still be flagged on a browser that revealed it before; the warning's advice (have the operator check) covers that case.

### 4. Confirmation codes, database-backup restore and re-anchoring

Restoring a database backup legitimately rolls rows back, so startup refuses afterwards. The same happens after restoring the state directory from a file backup: the anchor then replays to an older state, and the database's rows look newer than it. The refused start issues:
- a mismatch summary in the log, with counts per kind, including `unverifiable log` (part 2);
- a **confirmation code**: an HMAC-SHA-256 over the **full mismatch set** (for every affected row: user ID, item ID, kind, generation, envelope digest and details digest) and the current log positions, under a key derived from the active master key with HKDF info `keynest-anchor/v1/confirm`. It is shown as at least 80 bits (16 base32 characters).

**Where the code is shown.** As D18 decided for keyring codes (ADR-0026 part 3), the code never appears in the API log.
- The refused start writes it to `anchor/codes/reanchor.code` in the state directory, with atomic replacement. The directory is mode `0700` and the file `0600`, both owned by the API user. Each refused start replaces the file.
- The log records only that a code was issued and the file's path.
- The file is deleted when its code is used. A stale file does no harm, because the confirmed start recomputes the code and refuses one that no longer matches.

  A database writer can see every input, but not the key. So the writer cannot predict the code, or search for database changes that produce the same code.

The operator then starts once with `keynest.vault.anchor.reanchor=<that code>`.
- **The confirmed start recomputes the mismatch set.** If the code still matches, the start:
  - reports the counts again;
  - appends a snapshot of the database as it is now to each affected user's log;
  - records a security event;
  - continues.
- **It refuses** if the code does not match the recomputed set, or if nothing mismatches. So:
  - a database change between the refused start and the confirmed start is not accepted along with it;
  - a value left behind in an environment file cannot silently switch detection off.

- **Byte layout, as built.** The MAC input is the ASCII label `keynest-anchor/v1/confirm-set`, the number of affected users (4 bytes, big-endian), then for each user in UUID order: the user ID (16 bytes), the log position, the number of affected items (4 bytes) and, for each item in UUID order, the item ID (16), the kind in one byte (1 older, 2 newer, 3 changed, 4 unknown, 5 missing), the generation (8, big-endian), the envelope digest (32) and the details digest (32). A missing row carries the anchored state. The log position is one byte 0 for a user with no log; 1, the last sequence number (8) and the last MAC (32) for a verified log; or 2 and the SHA-256 of the file (32) for an unverifiable log, whose user is affected even with no rows. A user's affected items are all their rows when the log is absent or unverifiable, and otherwise the rows that differ from the anchor outside a pending record, together with a pending record's item whose row matches neither of its states. The HKDF uses the salt `keynest-state/v1`, as the log keys do; the code is the first 10 bytes of the MAC in base32. `scripts/generate-anchor-code-vectors.py` writes the known answers. A re-anchor replaces each affected user's log with one snapshot, continuing a verified log's numbering (`AnchorLog.replace`): a snapshot replaces the whole anchor either way, and replacing also works for a log that cannot be verified. A log whose records fail their MAC or framing checks, or break the format, refuses startup without a code; a log naming a master key the keyring lacks cannot be checked and counts as unverifiable.

The same mechanism confirms the first anchor of an existing installation (part 2). The operator page frames re-anchoring as *accepting the current database as the truth*, only after a deliberate restore. The database-backup procedure is ADR-0026's (part 5):
1. stop the API and lower the floors in reverse order;
2. restore the database;
3. restore a keyring backup only if startup reports a missing master key;
4. start, so that the sweep re-wraps restored data keys;
5. re-anchor with the code;
6. run the migration again for rows from before it;
7. raise the floors in order.

### 5. Exports and multiple instances

- **Exports.** Export snapshots already digest the envelope bytes, so a new generation changes the snapshot without a format change. If the generation is ever added to the snapshot explicitly, the snapshot label version is increased.
- **Multiple instances.** The advisory lock limits each state directory to one writing instance. D7 excludes a hosted instance, but self-hosters may still run replicas. Before several replicas become a supported statement, the anchor must move to a store that serializes writers across instances. That store is decided with the M2 shared-state work (E3).

### 6. Build order (D21)

1. **First slice, the anchor:** the per-user logs, the write order and reconciliation, the checks at read and at startup, compaction, confirmation codes and re-anchoring, the first anchor of an existing installation, and ADR-0026's anchor steps (re-signing during rotation, the retirement check on logs, step 7 of the rotation drill and the anchor counts in a keyring restore).
2. **Second slice:** item AAD v2 (joining ADR-0026's single migration pass and the AAD floor) together with the browser check, which needs its authenticated generations.

Each slice carries the evidence below that applies to it. The keyring's own second slice does not wait for either.

## Consequences

- **Benefits.**
  - A database-only rollback of item passwords or details is detected and refused: single items, many items or the whole database, unless the state directory was rolled back with it.
  - Revealed generations are authenticated, so the browser check can be trusted.
  - Security state gets one defined, checked home that is on by default.
- **Costs.**
  - Another volume to provision and back up.
  - Two `fsync`ed appends per vault write, serialized by one writer lock.
  - A scheduled compaction job.
  - A second full reseal migration (item AAD v2) and an AAD floor.
  - One confirmation step on upgrade and after each database-backup restore.
  - Single-instance operation until shared state exists.
- **Residual risks.**
  - Rolling back the database and the state directory together is undetected by the server. Only the browser check can notice it.
  - An item with a write in flight at a crash may be reconciled to its old state.
  - A party holding the master key and write access to the state directory can forge the anchor. That party can already decrypt everything.

## Alternatives considered

- **Counter only (part 1 without part 2).** Too weak, because a whole-row rollback carries its own old counter. Kept so that revealed generations are authenticated.
- **Browser memory only.** No setup, but it covers only items revealed on one device, never a fresh device or an unattended export.
- **Periodic signed snapshot instead of immediate recording.** Every change since the last snapshot would be unprotected, which conflicts with the owner's priority on hardening. Here the schedule controls compaction only.
- **One full-map file rewritten per write.** Simple, but each write costs the whole map, about 1 MB at 10,000 items. Replaced by per-user append-only logs.
- **Anchor kept in the database, signed.** A signature proves who wrote an anchor, not that it is current. An older signed anchor rolls back with the rows.
- **External transparency log or KMS-backed counter.** Strong, but adds a service dependency to every self-hosted installation. It can be offered later as another anchor store behind the same interface.
- **Accept the risk.** Rejected by the owner's December 7 direction.

## Required evidence before an implementation is accepted

1. **Item AAD v2.**
   - Known-answer vectors from an independent generator.
   - Negative tests: an old envelope with the current generation, the current envelope with an old generation, and a move across items all fail.
   - The migration targets v2 and never downgrades.
   - The AAD floor refuses v1 and legacy rows, including when `aad_version` has been rewritten, and refuses startup while rows are pending.
   - Restart and concurrency tests.
2. **State directory.**
   - Startup refusal tests: missing directory (at a non-default path), wrong owner, group or other permissions, a non-POSIX file system, and a second instance holding the lock.
   - Default-location tests: Docker, a persistent database outside Docker, and in-memory H2.
   - The Docker image directory and the named volume start with the right owner and mode, with a read-only root file system.
   - Atomic-replacement tests: a partial temporary file is never read.
3. **Anchor.**
   - Chain and HMAC tampering of complete records, and a missing log, are detected.
   - A truncated log shows up as rows newer than the anchor.
   - A crash during an append discards only the incomplete final record and reconciles correctly.
   - Rollback of a single item, of several items and of the whole database is detected, both at read and at startup, for envelopes and for each detail field, including the creation and last-update dates.
   - A crash injected after each write step leads to the specified reconciliation and nothing else.
   - While running, a known-committed write accepts only the new state.
   - A failed step 3 reports the write as uncertain.
   - Compaction preserves the current anchor and pending records, and follows the cron setting and the size threshold.
   - The upgrade code, the re-anchor code (correct, wrong, changed set, nothing mismatched) and the new-installation start.
   - Every failure message is fixed and carries no content.
   - Keys and codes: logs name their master key; a log under a key the keyring lacks is an `unverifiable log`; a rotation re-signs every log and keeps the old key until no log names it; log capture shows no confirmation code in any log line, and the code file is written atomically with mode `0600` in a `0700` directory and deleted when used.
   - A file-level restore of an older state directory is detected as rows newer than the anchor.
   - Compaction never runs at the same time as a rotation or a migration job.
4. **Rehearsal.** Real API starts through: upgrade, code, database backup, restore, refusal, re-anchor, migrate, raise the floors, reveal. This mirrors the ADR-0024 rehearsal.
5. **Browser check.** Web specs for the warning on revealed generations, and storage tests that only IDs and generations are stored.
6. **Docs.**
   - An operator page for the state directory: defaults, permissions, named volume versus bind mount, backup, single-instance deployment.
   - The anchor, compaction settings, confirmation codes and the upgrade step.
   - The updated database-backup procedure.
   - T05 and the database-migrations page.

## Questions

**Settled.** The four questions in #453 (on by default, write cost and file format, a second reseal for item AAD v2, item details) were answered on December 7 (Status). The state directory rules were accepted with ADR-0026 (D18), and the December 12 readiness revision brings in what that acceptance settled for keys, codes, migration and backups. Running several API instances stays with the M2 shared-state work (E3), as the owner agreed on December 11. The four questions that revision left open were settled by D21 (Status): the keyring's second slice goes ahead without waiting, the anchor follows the keyring, the anchor is built first, and the browser check is on for every account.

No question is open. The owner accepted this ADR on December 13 (D22).

## Deferred to later designs

- **Administrator and company level.** An administrator's view over users' anchors, and company-level anchors. These come with the administrator and organization features the owner planned from the start.
- **Administrator settings screen.** A screen for the compaction schedule and the other anchor settings.
