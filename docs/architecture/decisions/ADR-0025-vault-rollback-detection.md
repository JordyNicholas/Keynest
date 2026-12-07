# ADR 0025 — Vault rollback detection: item generations and an operator-held anchor

## Status

**Proposed** — December 7, 2026 (America/Sao_Paulo), #453.

This ADR is not accepted. Nothing in it is implemented, and nothing is approved by inference. Acceptance needs a recorded maintainer decision on the PR that changes this status, after the [questions below](#questions-to-settle-before-acceptance) are settled. Implementation then goes through focused major PRs, each carrying the evidence listed below.

The owner set the direction on December 7, 2026 ([roadmap §7](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions), D13):
- the operator-held anchor belongs in M2, because hardening security is a priority;
- the initial setup should be as simple as possible, while every security topic is covered and the setup design is explicit and easy to understand;
- Keynest gets a dedicated file location and a safe way to store this state.

## Context

[ADR-0024](ADR-0024-seal-v2-envelope.md) authenticates the Seal header. With its migration and format floor, it closes envelope substitution across items and across formats. One case stays open (threat model T05): **same-format rollback**.

- **The attack.** A database writer replaces an item's envelope with an **older envelope of the same item**, for example from a database backup or an earlier snapshot of the row. The old envelope still authenticates: same key, same item AAD, same format. The Manager shows the old password, and nothing notices. The writer controls every column of the row, including any version or counter column.
- **Why it matters.**
  - It can silently bring back a password the owner rotated after a compromise.
  - It can undo a change the owner relies on.
  - It needs no key, only write access to the database or its backups.
- **Why the database cannot detect it alone.** Any counter, digest or log kept only in the database can be rolled back together with the row. Detection needs state that the database writer cannot rewind, kept outside the database and under the operator's control.
- **Out of scope.** If the database and that outside state are rolled back together, the server alone cannot detect it. Only a party that remembers what it saw can, such as the owner's browser (part 3).

## Decision

### 1. Item generation, authenticated by item AAD v2

- **The counter.** Every vault row gets a `generation` (64-bit, starting at 1). Every write that seals a new envelope for the item increments it in the same transaction:
  - a password change;
  - a native-restore overwrite;
  - a migration reseal.

  A new item starts at 1. Edits that do not reseal the envelope, such as label-only edits, do not increment it.
- **Item AAD v2.** The generation joins the caller AAD, and `aad_version = 2` marks such rows:

  ```
  "keynest:vault-item" || 0x02 || userId (16) || itemId (16) || policyIdLen (4, BE) || policyId || generation (8, BE)
  ```

  Seal v2 itself does not change: the generation lives in the caller AAD, not in the envelope header.
- **What item AAD v2 adds, and what it does not.**
  - **Not a rollback defence on its own.** A database writer who puts back an old envelope also puts back the old generation and the old `aad_version`. The row then opens as it did then.
  - **The generation becomes authenticated.** A reveal proves which generation the envelope was sealed for. A writer cannot raise the generation column to hide a rollback from a browser that checks revealed generations (part 3).
  - Crash recovery does not depend on it: the anchor's pending entries handle that (part 2).
- **AAD floor.** Rows move from item AAD v1 (and legacy) to v2 through the ADR-0024 migration mechanism: restart-safe progress, the owner lock, and failures counted and retried. That mechanism must learn that v2 is the target, because today it treats every `aad_version` other than 1 as pending.
  - A separate operator setting, `keynest.vault.aad-floor=v2`, then refuses rows whose AAD version is lower.
  - Without this floor, a writer could set `aad_version = 1` and put back an envelope from before the migration.
  - The ADR-0024 format floor and this AAD floor are both operator configuration, so a database writer cannot lower them.

### 2. The Keynest state directory and the anchor

**The state directory.** Keynest gets one dedicated, explicit location for security state that must not live in the database: `keynest.state-dir`, set with the environment variable `KEYNEST_STATE_DIR`.

- **Startup checks** (any failure refuses startup and names which check failed):
  - the directory exists and is owned by the API's user;
  - on POSIX file systems, it has no group or other permissions (`0700`);
  - non-POSIX file systems (Windows, some network file systems) are not supported in the first version, and startup refuses on them;
  - as a best-effort check, the path is not inside a database data directory the API can see; when PostgreSQL runs elsewhere, the operator page covers this instead.
- **Docker.**
  - The API image creates `/var/lib/keynest/state`, owned by its user (uid 10001) with mode `0700`. Docker copies that ownership into a new named volume on its first mount.
  - The Compose files mount a named volume of its own (`keynest_state`), separate from `keynest_pg`, so a database backup never contains it. The container root file system stays read-only.
  - For a bind mount, the operator page gives the commands to create the directory as uid 10001 with mode `0700`.
- **One writer.** At startup the API takes an operating-system advisory lock on `state.lock` (`FileChannel.tryLock`). The lock is released when the process dies, so a killed container leaves no stale lock. A second instance against the same directory refuses to start. Consequences, documented on the operator page:
  - rolling deployments must use stop-then-start (`Recreate`), not overlapping updates;
  - NFS and other shared network file systems are not supported.
- **Contents.**
  - The anchor (this ADR).
  - Possibly other security state, such as a keyring or an unseal-at-boot artifact. Whether that state lives here is decided in the keyring ADR (D5), not here.
  - Each kind of file gets its own subdirectory and format version.
- **Writes.** Atomic: write a temporary file, `fsync` it, rename it, `fsync` the directory. A partial temporary file is never read as state. No secret is ever logged.

**The anchor.** `anchor/vault-anchor.v1` holds:
- for every vault row: its item ID, its committed generation, and a SHA-256 digest of its envelope bytes;
- optionally, one *pending* entry per item: the next generation and digest (see "Write order");
- a sequence number, incremented on every rewrite.

The whole file is authenticated with HMAC-SHA-256 under an anchor key derived with HKDF-SHA-256:
- input key: the vault key (reusing it as HKDF input next to its AES-GCM use is acceptable, because the HKDF label separates the two uses);
- salt: the constant `keynest-state/v1`;
- info: `keynest-anchor/v1`.

No new secret has to be set up. When the M2 keyring lands, the input key changes to whatever the keyring ADR decides, and a key rotation re-signs the anchor atomically. The anchor uses no public-key cryptography, so D11 does not apply.

The sequence number is **not** a defence against an older anchor file: nothing else holds its expected value. An older anchor paired with the current database already shows up as row mismatches. The sequence number exists to bind re-anchor confirmations (part 4) and to make operator reports unambiguous.

**Write order** (intent first, under one process-wide writer lock for vault writes). Every write that changes a row's envelope or its existence goes through it: create, password update, delete, native restore (new rows and overwrites), and migration reseals. A future account deletion, which cascades to `vault_items`, will too.
1. Rewrite the anchor with a pending entry for the item (the next generation and digest, or a pending deletion).
2. Commit the database transaction.
3. Rewrite the anchor again, promoting the pending entry to committed. Only then does the API report success.

If the process crashes between steps, the next start or read finds the row either at the committed entry (step 2 never happened) or at the pending entry (step 3 never happened). Either is accepted, and step 3 is completed. Nothing else is accepted. If step 3 fails while the process keeps running, the API reports the write as uncertain, the way browser sessions already do, and the pending entry keeps the item readable. Reads never see a false mismatch, because a row being written is covered by its pending entry.

For multi-row writes (restore, a migration batch), the pending entries for all rows go in one anchor rewrite, and so do their promotions. The anchor is rewritten once per transaction, not once per row.

**When it is checked.**
- **On every read of an envelope** (reveal, export, restore comparison, the duplicate check): the row's generation and envelope digest must match its committed or pending entry. If they do not, the read is refused with a fixed error. A security event records the item ID and the kind of mismatch (older, newer, unknown row, missing row), never content.
  - Because one mismatched row also blocks the duplicate check, creating an item with the same username and URL is refused with the same fixed error until the operator acts.
- **At startup:** the anchor's HMAC is verified, then every row is compared with the anchor. Any mismatch refuses startup, naming counts per kind only.
- **A missing anchor file** while the database has vault rows is a mismatch, not a fresh start.

**Turning it on.** The anchor is off by default at first (`keynest.vault.anchor.enabled=false`), like the ADR-0024 floor. In order:
1. set the state directory;
2. run the AAD v2 migration and raise the AAD floor;
3. enable the anchor.

The first anchor is built from the database as it is at that moment, with an explicit operator confirmation, so that state is trusted as the starting point. Whether the anchor becomes the default for new installations is a separate, later decision (see the questions).

### 3. Optional browser check

- The Web client keeps, per account, the highest **revealed** generation it has seen for each item, in the browser's local storage. Revealed generations are authenticated by item AAD v2. Generations in list responses are not, because lists do not decrypt.
- When a reveal returns a lower generation, the client warns the owner and never repairs anything automatically.
- It stores item IDs and generations only, never labels or secrets.
- **Limits:**
  - clearing site data clears it;
  - it protects only items already revealed on that device;
  - it is a cheap second signal, and the only one that can notice a rollback of the whole system.

### 4. Database-backup restore and re-anchoring

Restoring a database backup legitimately rolls rows back, so startup refuses afterwards. The refused start prints a mismatch summary:
- counts of older, newer, unknown and missing rows;
- a short **confirmation code**, derived from the anchor's sequence number and a digest of that summary.

The operator then starts once with `keynest.vault.anchor.reanchor=<that code>`.
- **Code matches.** The start reports the counts again, rebuilds the anchor from the database as it is now, increments the sequence number, records a security event and continues.
- **Code does not match** the current mismatch, or nothing mismatches. Startup is refused. A value left behind in an environment file therefore cannot silently turn detection off.

The operator page frames re-anchoring as *accepting the current database as the truth*, to do only after a deliberate restore. In the ADR-0024 database-backup procedure, re-anchoring happens right after the restore. The full order is:
1. lower the floors;
2. restore;
3. re-anchor with the code;
4. migrate;
5. raise the floors.

### 5. Exports and multiple instances

- **Export snapshots** already digest the envelope bytes, so a new generation changes the snapshot without format changes. If the generation is ever added to the snapshot explicitly, the snapshot label version is increased.
- **Multiple API instances.** The advisory lock limits each state directory to one writing instance. D7 excludes a hosted instance, but self-hosters may still run several replicas. Before running several replicas becomes a supported statement, the anchor must move to a store that serializes writers across instances, decided with the M2 shared-state work (E3).

## Consequences

- **Benefits.**
  - A database-only rollback of any single item, of many items or of the whole database is detected and refused, unless the state directory was rolled back with it.
  - Revealed generations are authenticated, so the browser check can be trusted.
  - Security state gets one defined, checked home.
- **Costs.**
  - Another volume to provision and back up.
  - Two anchor rewrites per vault write, serialized by one writer lock.
  - A second full reseal migration (AAD v2), plus an AAD floor.
  - Re-anchoring after restores becomes part of the operator procedure.
  - Single-instance operation until shared state exists.
- **Residual risks.**
  - A rollback of the database and the state directory together is undetected by the server; only the browser check can notice it.
  - A party holding the vault key and write access to the state directory can forge an anchor. That party can already decrypt everything.

## Alternatives considered

- **Counter only (part 1 without part 2).** Too weak, because a whole-row rollback carries its own old counter. Kept so that revealed generations are authenticated.
- **Browser memory only.** No setup, but it covers only items already revealed on one device. It cannot protect a fresh device or an unattended export.
- **Periodic signed snapshot instead of a synchronous anchor.** Simpler, but every change since the last snapshot is unprotected. That conflicts with the owner's priority on hardening.
- **Anchor kept in the database, signed.** A signature proves who wrote an anchor, not that it is current. An older signed anchor rolls back with the rows.
- **External transparency log or KMS-backed counter.** Strong, but it adds a service dependency to every self-hosted installation. It can be offered later as another anchor store behind the same interface.
- **Accept the risk.** Rejected by the owner's December 7 direction.

## Required evidence before an implementation is accepted

1. **Item AAD v2.**
   - Known-answer vectors from an independent generator.
   - Negative tests: an old envelope with the current generation, the current envelope with an old generation, and a move across items all fail.
   - The migration targets v2 and never downgrades.
   - The AAD floor refuses v1 and legacy rows, including when `aad_version` has been rewritten.
   - Restart and concurrency tests.
2. **State directory.** Startup refusal tests for:
   - a missing directory, a wrong owner, group or other permissions;
   - a non-POSIX file system;
   - a second instance holding the lock.

   The Docker image's directory and the named volume start with the right owner and mode, and the root file system stays read-only. Atomic-write tests show a partial temporary file is never read.
3. **Anchor.**
   - Detection of HMAC tampering and of a missing file while rows exist.
   - Detection of a single-row rollback, a multi-row rollback and a whole-database rollback, each at read time and at startup.
   - A crash injected after each write step leads to an accepted roll-forward and nothing else.
   - A newer-than-pending row is refused.
   - A failed step 3 reports the write as uncertain while the item stays readable.
   - Re-anchoring with a correct code, a wrong code, and a code left set when nothing mismatches.
   - Every failure message is fixed and carries no content.
4. **Rehearsal.** Real API starts: back up the database, restore it, see the refusal, re-anchor with the code, migrate, raise the floors, reveal. This mirrors the ADR-0024 rehearsal.
5. **Browser check.** Web specs for the warning on revealed generations, and storage tests showing only IDs and generations are stored.
6. **Docs.**
   - An operator page for the state directory: permissions, named volume versus bind mount, backups, one-instance deployment.
   - The anchor and re-anchoring.
   - The updated database-backup procedure.
   - T05 and the database-migrations page.

## Questions to settle before acceptance

- **Default.** Should the anchor become default-on for new installations in M2, once the evidence above exists?
- **Write cost and file format.** Two rewrites of a full map per write is simple. At roughly 60 to 100 bytes per item, 10,000 items means about 1 MB per rewrite. Should the first version instead use an HMAC-chained append-only log with periodic compaction, or one file per owner? Or should it accept the full map up to a documented item count?
- **Is item AAD v2 worth a second full reseal?** It authenticates revealed generations, which makes the browser check trustworthy. An anchor-only design would skip a migration but lose that, and with it the only signal for a whole-system rollback.
- **Metadata.** Should the anchor also cover item metadata (label, username, URL, expiry), so a rollback of those fields is detected too? This ADR covers envelopes only. A deleted item that reappears is already caught as an unknown row.
