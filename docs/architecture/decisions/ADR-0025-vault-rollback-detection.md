# ADR 0025 — Vault rollback detection: item generations and an operator-held anchor

## Status

**Proposed** — December 7, 2026 (America/Sao_Paulo), #453. It is not accepted, and nothing here is implemented or approved by inference. Acceptance needs a recorded maintainer decision on the PR that changes this status. Implementation then goes through focused major PRs with the evidence listed below.

The owner set the direction on December 7, 2026 (recorded in the [roadmap §7](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions)):
- the operator-held anchor belongs in M2, because hardening security is a priority;
- the initial setup should be as simple as possible, while every security topic is covered and the setup design is explicit and easy to understand;
- Keynest gets a dedicated file location and a safe way to store this state.

## Context

[ADR-0024](ADR-0024-seal-v2-envelope.md) authenticates the Seal header. With the migration and the format floor it closes envelope substitution across items and across formats. One case stays open (threat model T05): **same-format rollback**.

- **The attack.** Someone who can write to the database replaces an item's envelope with an **older envelope of the same item**, for example from a database backup or an earlier snapshot of the row. The old envelope still authenticates: same key, same item AAD, same format. The Manager shows the old password and nothing notices.
- **Why it matters.** It can silently bring back a password the owner rotated after a compromise, or undo a change the owner relies on. It also needs no key: only write access to the database or its backups.
- **Why the database cannot detect it alone.** Any counter, digest or log kept only in the database can be rolled back together with the row. Detection therefore needs state that the database writer cannot rewind. That state lives outside the database, under the operator's control.
- **Out of scope.** Whole-system rollback, where the database and that outside state are rolled back together, cannot be detected by the server alone. Only a party that remembers what it saw can detect it, such as the owner's browser (part 3).

## Decision

### 1. Item generation, bound in the encryption

- **New column.** Every vault row gets a `generation` (64-bit, starting at 1). Each write that seals a new envelope for the item increments it in the same transaction: a password change, a restore overwrite, or a migration reseal. Label-only edits do not change the envelope and do not increment it.
- **Item AAD v2.** The generation joins the caller AAD:

  ```
  "keynest:vault-item" || 0x02 || userId (16) || itemId (16) || policyIdLen (4, BE) || policyId || generation (8, BE)
  ```

  `aad_version = 2` marks such rows. Item AAD v1 rows move to v2 through the existing ADR-0024 migration mechanism, with the same restart-safe progress, the same owner lock and the same floor pattern. Seal v2 itself does not change: the generation lives in the caller AAD, not the envelope header.
- **What this catches on its own.** It does **not** detect a rollback of the whole row. A copied old envelope still fits its old generation. What it does:
  - stops an old envelope from being combined with the current generation (a partial rollback);
  - gives every envelope a number that the anchor (part 2) and the browser (part 3) can check without decrypting.

### 2. The operator-held anchor in the Keynest state directory

**The state directory.** Keynest gets one dedicated, explicit location for security state that must not live in the database: `keynest.state-dir` (environment variable `KEYNEST_STATE_DIR`).

- **Startup checks.** The directory must exist. It must be owned by the API's user, with no access for group or others (`0700` on POSIX). It must not be inside the database's data directory. Startup refuses otherwise and says which check failed.
- **Docker layout.** The Compose files mount it as a named volume of its own (`keynest_state`), separate from `keynest_pg`. A database backup then never contains it.
- **What it holds.** The anchor (this ADR), plus anything the keyring work (M2, [D5](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions)) later decides to keep there, such as a sealed keyring or an unseal-at-boot artifact. Each kind of file gets its own subdirectory and format version.
- **How it is handled.** Files are written atomically (write a temporary file, `fsync`, rename, `fsync` the directory). No secret is ever logged. The operator page explains what is in the directory, why it is kept apart from the database, and how to back it up.

**The anchor.** `anchor/vault-anchor.v1` records, for every vault row:
- the item ID;
- its generation;
- a SHA-256 digest of its envelope bytes.

It also records a monotonically increasing anchor sequence number. The whole file is authenticated with HMAC-SHA-256 under an anchor key. The key is derived from the vault key with HKDF-SHA-256 and the label `keynest-anchor/v1`, so no new secret has to be set up. When the M2 keyring lands, the derivation follows the keyring's root key instead.

**When it is written.** The anchor is updated synchronously, as part of each vault write:
1. the database transaction commits;
2. the anchor file is rewritten atomically;
3. the API only then reports success.

The anchor-rewrite step has a known failure mode. If it fails after the commit, the API reports the write as uncertain, the same way browser sessions already report uncertain outcomes. It also marks the anchor *stale*. A stale anchor refuses reads of that item until an operator re-anchors (part 4). An anchor can therefore only ever be behind the database for items the operator has explicitly accepted, never silently.

**What is checked, and when.**
- **On every read of an envelope** (reveal, export, restore comparison, the duplicate check): the row's generation and envelope digest must match the anchor entry. If not, the read is refused with a fixed error, and a security event records the item ID and the kind of mismatch, never content.
- **At startup:** the anchor's HMAC and sequence number are verified, and every row is compared with it. On any mismatch startup is refused, naming counts only, unless the operator passes the explicit re-anchor command (part 4).
- **Missing anchor:** a missing anchor file with existing vault rows is a mismatch, not a fresh start.

**Opt-in, then default.** The anchor is off by default at first (`keynest.vault.anchor.enabled=false`), like the ADR-0024 floor. It becomes the default for new installations only after the rollout evidence exists; that switch is a separate recorded decision. An installation turns it on in this order:
1. set the state directory;
2. run the generation migration;
3. enable the anchor, which creates the first anchor from the current rows with an explicit operator confirmation.

### 3. Optional browser check

- **What the browser remembers.** The Web client keeps the highest generation it has seen for each item, per account, in the browser's local storage.
- **What it does.** When a reveal or list returns a lower generation for an item, it warns the owner and never auto-repairs. It stores generations and item IDs only, never labels or secrets.
- **Limits.** Clearing site data clears it. It protects only items already seen on that device. It is a cheap second signal, and the only one that can notice a whole-system rollback.

### 4. Database-backup restore and re-anchoring

Restoring a database backup legitimately rolls rows back. After a restore the anchor no longer matches the rows, so startup refuses. The operator then runs an explicit, logged command, `keynest.vault.anchor.reanchor=confirm`, for one start. It:
1. reports how many rows differ and how (older generation, unknown row, missing row);
2. rebuilds the anchor from the database as it is now;
3. increments the anchor sequence number;
4. records a security event.

The operator page frames re-anchoring as *accepting the current database as the truth*. It is done only after a deliberate restore, never to silence an unexplained mismatch.

### 5. Multiple API instances

The anchor file assumes one writing API instance per state directory, which matches D7 (self-hosted). Before multi-replica deployment becomes a supported statement, the anchor must move to a store that serializes writers across instances, such as a shared state service decided with the M2 shared-state work (E3). Until then, startup records the instance's ownership of the state directory with a lock file. A second instance refuses to start against the same directory.

## Consequences

- **Benefits.**
  - A database-only rollback of any single item, of many items or of the whole database is detected and refused, provided the state directory was not rolled back with it.
  - Partial rollbacks are caught by the AAD even without the anchor.
  - The state directory gives later key-custody work a defined, checked home instead of environment variables only.
- **Costs.**
  - One more volume to provision and back up.
  - One extra synchronous file write per vault write.
  - A new failure mode (stale anchor), which fails closed.
  - Re-anchoring after restores becomes part of the operator procedure.
- **Residual risks.**
  - Rolling back the database and the state directory together stays undetected by the server; only the browser check sees it.
  - A party holding both the vault key and write access to the state directory can forge an anchor. That party can already decrypt everything.

## Alternatives considered

- **Counter only (part 1 without part 2).** Too weak: a whole-row rollback carries its own old counter. It is kept as the base layer.
- **Browser memory only.** No setup, but it covers only items already seen on one device, and it cannot protect a fresh device or an unattended export.
- **Periodic signed snapshot instead of a synchronous anchor.** Simpler to write, but every change since the last snapshot is unprotected. That window conflicts with the owner's priority on hardening.
- **Anchor kept in the database, signed.** A signature proves who wrote the anchor, not that it is current. An older signed anchor rolls back with the rows.
- **External transparency log or KMS-backed counter.** Strong, but it adds a service dependency to every self-hosted installation. It can be offered later as an alternative anchor store behind the same interface.
- **Accept the risk.** Rejected by the owner's December 7 direction.

## Required evidence before an implementation is accepted

1. **Item AAD v2.** Known-answer vectors from an independent generator. Negative tests show that an old envelope with the current generation, the current envelope with an old generation, and a cross-item move all fail. The ADR-0024 migration mechanism moves item AAD v1 rows to v2, with restart and concurrency tests.
2. **State directory.** Startup refusal tests for a missing directory, wrong owner, group or world access, a location inside the database directory, and a second instance holding the lock. Atomic write and crash tests: a partial temporary file is never read as the anchor.
3. **Anchor.** Tests for:
   - HMAC tampering;
   - a lower sequence number;
   - a missing file with existing rows;
   - a single-row rollback, a multi-row rollback and a whole-database rollback, each detected at read and at startup;
   - the stale path after a failed anchor write;
   - re-anchoring with its counts and security event.

   All failure messages are fixed and carry no content.
4. **Rehearsal.** A test with real API starts: database backup, restore, refusal, re-anchor and reveal. This mirrors the ADR-0024 rehearsal.
5. **Browser check.** Web specs for the warning, plus storage tests showing that only IDs and generations are stored.
6. **Docs.** An operator page for the state directory (permissions, volumes, backup) and for the anchor, re-anchoring and restore. Updates to T05 and to the database-migrations page.

## Questions to settle before acceptance

- **Default.** Should the anchor become default-on for new installations in M2, once the evidence above exists?
- **Synchronous writes.** Is one synchronous anchor write per vault write acceptable, or is a small bounded batch with a clearly documented window preferred?
- **Metadata.** Should the anchor also cover item metadata (label, username, URL, expiry), so that rolling back those fields is detected too? This ADR covers envelopes only. A deleted item that reappears is already caught as an unknown row.
