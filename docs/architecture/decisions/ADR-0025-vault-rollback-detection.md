# ADR 0025 — Vault rollback detection: item generations and an operator-held anchor

## Status

**Proposed** — December 7, 2026 (America/Sao_Paulo), #453. It is not accepted, and nothing in it is implemented or approved by inference. Acceptance needs a recorded maintainer decision on the PR that changes this status. Implementation then goes through focused major PRs that each carry the evidence listed below.

The Keynest state directory rules in part 2 (location and defaults, startup checks, owner-only permissions, the single-writer lock and atomic replacement) were accepted on December 11, 2026 through [ADR-0026](ADR-0026-keyring-and-rotation.md) (D18), which relies on them. The rest of this ADR stays proposed.

**Readiness revision, December 12, 2026 (#453).** ADR-0026 was accepted and its first slice merged before this ADR, so this revision brings in what that acceptance already settled for the anchor. The status stays **Proposed**.
- The anchor and confirmation keys derive from the keyring's active master key, and each log names that key (part 2).
- Confirmation codes go to an owner-only file in the state directory and never to the API log, as D18 decided for keyring codes (part 4).
- The AAD v2 migration, the floors and the database-backup procedure follow ADR-0026's single migration pass, floor order and restore steps (parts 2 and 4).
- Restoring the state directory from a file backup rolls the anchor back too, which startup reports like any rollback (part 4).

Four questions remain for the owner (Questions).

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
  - **Rotation.** A master key rotation re-signs every log from the verified in-memory anchor state (ADR-0026 part 3, step 3). A retiring master key is not retired, and its bytes are not removed, while any log still names it.
  - Using the master key both to wrap data keys (AES-GCM) and as HKDF input is acceptable: the two are unrelated primitives with no known cross-use attack, and HKDF's info labels separate the derived keys.
  - With the keyring switched off (ADR-0026 part 2) there is no master key and no state directory. What the anchor does then is question 2.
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

The schedule decides only when files are tidied. It never delays recording. Compaction takes the writer lock one user at a time, so vault writes are paused only briefly. It never runs at the same time as a key rotation or a migration job (ADR-0026 part 3). It writes the snapshot from the anchor state held in memory, which includes commits whose `commit` append failed, and it never drops a pending record. These are operator settings today. An administrator settings screen can expose them once administrator features exist.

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

**On by default.** `keynest.vault.anchor.enabled` defaults to `true`. It becomes the shipped default once the evidence below exists.
- **New installation** (an empty vault and no anchor): the anchor starts automatically.
- **Existing installation** (vault rows but no anchor): the first start refuses and issues a one-time confirmation code (part 4). Starting again with that code (part 4) creates the first anchor from the database as it is then. That is the one explicit step that decides what is trusted.
- **Operators who must defer** can set `keynest.vault.anchor.enabled=false`. The operator page explains what that leaves open.
- **Order for existing installations:**
  1. confirm the first anchor;
  2. later, with `seal-format=v2`, run the AAD v2 migration and raise the AAD floor.

  The anchor does not need item AAD v2 to detect rollback. Item AAD v2 adds authenticated generations for the browser check.
- **One migration pass.** The AAD v2 migration is not a separate job. It joins ADR-0026's single migration pass, which reseals each row once, straight to its target (Seal v2, the user's data key, item AAD v2), and never downgrades. The floors are raised in ADR-0026's order: the Seal floor, then the AAD floor, then the legacy-key floor (ADR-0026 part 4).

### 3. Optional browser check

- **What it stores.** The Web client keeps, per account, the highest **revealed** generation it has seen for each item, in the browser's local storage.
  - Revealed generations are authenticated by item AAD v2. Generations in list responses are not, because lists do not decrypt, so the check uses only revealed ones.
  - It stores item IDs and generations only, never labels or secrets.
- **What it does.** When a reveal returns a lower generation, it warns the owner and never auto-repairs.
- **Limits.**
  - Clearing site data clears it.
  - It protects only items already revealed on that device.
  - It is a cheap second signal, and the only one that can notice a rollback of the whole system.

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

**Settled.** The four questions in #453 (on by default, write cost and file format, a second reseal for item AAD v2, item details) were answered on December 7 (Status). The state directory rules were accepted with ADR-0026 (D18), and the readiness revision brings in what that acceptance settled for keys, codes, migration and backups. Running several API instances stays with the M2 shared-state work (E3), as the owner agreed on December 11.

**Open, for the owner.**
1. **Does the keyring's second slice wait for this ADR?** Only its anchor steps need the anchor: re-signing logs during rotation, the retirement check on logs, step 7 of the rotation drill and the anchor counts in a keyring restore. Scheduled rotation, unlock at startup, the compromise procedure and data key rotation by code do not.
   - (a) Wait until this ADR is accepted and built, as the roadmap says today.
   - (b) Build those four parts now, and add the anchor steps when the anchor lands. *Maintainer's suggestion*, because nothing in them depends on the anchor.
2. **What does the anchor do when the keyring is switched off?** Keyring-off mode exists for hosts without a persistent disk, such as the Render test deployment. It has no master key and no state directory.
   - (a) The anchor follows the keyring: keyring off means anchor off, and the startup log says that rollback detection is off too. *Maintainer's suggestion*: one key path, nothing new to set on such hosts, and an anchor could not survive a restart there anyway.
   - (b) The anchor runs on the environment vault key with a state directory of its own. This adds a second key path and a later move to the master key, and still fails on hosts without a persistent disk.
   - (c) Startup refuses unless the operator also sets `keynest.vault.anchor.enabled=false`. Most explicit, but one more required setting on every such host.
3. **In what order are the three layers built?**
   - (a) The anchor first (logs, write order, checks, codes, compaction), then item AAD v2 and the browser check together as a later slice. *Maintainer's suggestion*: the anchor is the actual protection, and item AAD v2 matters only for the browser check.
   - (b) Item AAD v2 first, so that installations which have not yet migrated to data keys reseal only once. The only known deployment, the test deployment, keeps the keyring off, so few installations would gain.
   - (c) All three in one slice. One release, but a much larger security change to review at once.
4. **Is the browser check on for everyone?** It keeps item IDs and revealed generations (never labels or secrets) in the browser's local storage, and only warns.
   - (a) On for every account, with no setting. *Maintainer's suggestion*, in line with "on by default, no setup" (D13).
   - (b) Off until the user turns it on in the Manager's settings. Fewer devices keep any data, but few users would turn it on.
   - (c) Not built. Rollback of the database and the state directory together then goes unnoticed.

## Deferred to later designs

- **Administrator and company level.** An administrator's view over users' anchors, and company-level anchors. These come with the administrator and organization features the owner planned from the start.
- **Administrator settings screen.** A screen for the compaction schedule and the other anchor settings.
