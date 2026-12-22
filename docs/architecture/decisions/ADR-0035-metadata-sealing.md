# ADR 0035 — Sealing Vault item metadata

## Status

**Accepted** — December 22, 2026 (America/Sao_Paulo), #583, owner decision D34 ([roadmap §7](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions)). Proposed the same day. The second of the four "next ADR" items that ADR-0033 §5 listed and the owner accepted with it (D30): passkeys (ADR-0034, built), metadata sealing, recently deleted and the zero-knowledge study, proposed one at a time. It answers threat-model row **T07** (a database or backup disclosure exposes metadata) and the part of **T27** that adds kinds and links to it. The owner asked for it on December 22 ("Write it").

**Built** — December 22, 2026: steps 1 and 2 together in #584 (merged on the owner's "Merge #584"), step 3 with the [operator page](../../operators/metadata-sealing.md), the Seal format page and threat model rows T07 and T27.

**Owner decision, December 22, 2026 (D34).** Asked whether to accept this ADR with the maintainer's four suggestions in §10, the owner answered: "Accept ADR-0035". So:
1. The label is sealed too, with the URL, username, item rules and full policy ID; search and sort run in memory on the server.
2. Kinds, the recovery-code count, links between items and all dates stay plain, as T07's stated residual.
3. The plain policy ID keeps only its family, with item AAD v3.
4. It is built now in the three steps of §9, with rollback through the plain-again mode. Each code step still needs his yes before it merges.

## Context

### What is plain today

Only one column of `vault_items` is sealed: `envelope_bytes`, the password or a kind's secret, as Seal v2 under the owner's data key (ADR-0024, ADR-0026). Everything else is plain in the database and in every database backup:

| Column | Example | What it tells a reader of the database |
| --- | --- | --- |
| `label` | *Chase checking* | Which bank, employer, doctor or service the owner uses |
| `url` | `https://login.chase.com` | The same, exactly |
| `username` | `j.smith@example.com` | The owner's identity at that site |
| `item_rules` | `minlength: 12; required: digit;` | A site's password rules; little on its own |
| `policy_id` | `keynest.site.chase.com.2026-12-01` | **The site's domain, even if `url` were sealed** (site rules, ADR-0030), an owner ID (`keynest.account.<owner>.<uuid>`, `keynest.length-blocklist.v1.<owner>.<uuid>`) or a hash of the item's own rules |
| `kind`, `codes_left`, `for_item` | `recovery-codes`, `3`, another item's ID | That the owner keeps recovery codes for an item, and how many are left (ADR-0031) |
| `expires_at`, `last_rotated_at`, `notify_before_days`, `created_at`, `updated_at`, `generation` | dates | When each password was made and changed |

The owner's `users` row is also plain: the email (the sign-in name), the account password rules (`password_policy`, which can hold personal blocked words), the reminder and delivery addresses. Passkey names (ADR-0034) are plain.

T07 reads: "Labels, URLs, usernames, emails, timing, and policy metadata are plaintext. Encrypt/minimize metadata only through a versioned design; protect backups separately from keys." ADR-0033 §5 suggested sealing usernames, URLs and notes under the owner's data key, and either keeping the label and kind plain for listing, or sealing them too and sorting in the browser. Keynest has no notes field (ADR-0031).

### What uses the plain fields

| Use | Fields | Where |
| --- | --- | --- |
| Search, sort and pages of the Vault list | `label`, `url`, `username` (`LIKE`), `kind`, `expires_at`; sort by `lower(label)` or `expires_at` | SQL in `VaultMetadataQueries`; Manager Web asks the server for one page at a time |
| Overview and counts | `expires_at`, `updated_at`; shows `label`, `url` | SQL |
| Duplicate check on create | equality on `username`, `url`, `kind` | SQL |
| Restore conflict check | equality on `url` and `username`, and on `label` when one of them is missing | SQL |
| Site rules for an item | `url` | Read on the server |
| Expiry reminders | dates, `policy_id`; no label in the mail | A background scan of every row |
| Health report | `label`, `url`, `username`, dates, `kind`, `codes_left` | Already opens every envelope |
| Rollback anchor (ADR-0025) | a digest of `label`, `username`, `url`, `policy_id`, the dates, the reminder days and `aad_version` (not `kind`, `codes_left`, `for_item` or `item_rules`) | `VaultAnchorRow` |
| Export | every field, inside a passphrase-encrypted file; a snapshot digest over the plain fields catches a change between preview and download | The file is unchanged by this ADR |
| Other readers | the unpaged `GET /vault/items`, the password checks against the username (on save and in the health report), the restore comparison's candidate digest, the active item rules | Read on the server |

### What sealing can and can't protect

Keynest opens secrets on the server (ADR-0001, ADR-0006). Sealing metadata under the owner's data key protects it from someone who has **the database or a database backup but not the state directory** that holds the master keys: a leaked dump, a stolen backup, a database host or provider, a read-only SQL injection. It does not protect against someone who controls the running API, or who has both the database and the state directory. That is the zero-knowledge study's question, the fourth ADR in this series.

## Decision

### 1. What is sealed

Each item gets one more sealed field, `metadata_envelope`: a Seal v2 envelope under the owner's current data key, holding a small versioned JSON document:

```json
{"v":1,"label":"…","url":"…","username":"…","itemRules":"…","policyId":"…"}
```

- **Sealed:** the label, the URL, the username, the item's own password rules and the full policy ID.
- **AAD:** `keynest:vault-item-metadata` ‖ `0x01` ‖ owner ID ‖ item ID ‖ generation. A database writer can no longer move one item's URL or username to another item, or edit them, without the open failing; today they can (ADR-0025 residual). **Every edit now bumps the generation**, metadata-only edits included (today a rename does not), so an older metadata envelope of the same item no longer opens either.
- **Keyring off:** installations that run with the keyring off (`KEYNEST_KEYRING_ENABLED=false`, such as a test deployment with no persistent disk) seal the metadata under the environment vault key instead, with the same AAD, as they seal passwords today.
- **After sealing,** the plain `label`, `url`, `username` and `item_rules` columns are set to NULL (V30 drops `label`'s NOT NULL), and `policy_id` keeps only what §3 says. `metadata_envelope` is a byte column sized for the document: its fields' limits add up to about 4.7 KB before JSON escaping.
- The data key's encryption count (ADR-0026) counts these seals too; at about two seals per write it stays far below the rotation point.

### 2. What stays plain, and why

| Field | Why it stays plain |
| --- | --- |
| `kind`, `codes_left`, `for_item` | The list and the health report warn about low recovery codes without opening anything (ADR-0031 §5). Without the label and URL they say only "an item of this kind exists". |
| `expires_at`, `last_rotated_at`, `notify_before_days`, `created_at`, `updated_at` | Expiry filters, the overview and the reminder scan run in SQL across every owner. Timing stays visible; the threat model says so. |
| `generation`, `seal_version`, `aad_version`, `data_key_sealed` | Bookkeeping the readers and the anchor need before opening. |

### 3. Policy IDs without the domain

`policy_id` stays plain for the reminder scan and the AAD of the password envelope, but it no longer names a site, an account or a rules hash:

| Today | Plain column after this ADR | The full ID |
| --- | --- | --- |
| `keynest.default.v1` and other built-in IDs | unchanged | — |
| `keynest.kind.<kind>.v1` | unchanged | — |
| `keynest.site.<domain>.<date>` | `keynest.site` | In the sealed metadata |
| `keynest.account.<owner>.<uuid>` | `keynest.account` | In the sealed metadata |
| `keynest.length-blocklist.v1.<owner>.<uuid>` | `keynest.account` | In the sealed metadata |
| `keynest.page.<hash>` | `keynest.page` | In the sealed metadata |
| Any other ID that is not built in and not a kind ID (`keynest.converted`, `keynest.exported`, or one a restore brought in) | `keynest.other` | In the sealed metadata |

The password envelope's AAD binds the full policy ID today (item AAD v2). A new **item AAD v3** binds the owner, the item, the generation, the plain family and a SHA-256 digest of the full policy ID from the sealed metadata, so opening a password first opens the metadata, and the open also checks that the family matches the full ID. A database writer who edits the plain family is refused at the next open, and the plain-column readers (the kind check and the reminder timing) are checked against it. One extra AES-GCM open per reveal is negligible. Expiry reminders already use the account window for every policy that is not built in (the T26 fix, #575), so they need only the family. Code that asks whether an item is under site rules or its own rules (today by the `keynest.site.` and `keynest.page.` prefixes) reads the full ID from the sealed metadata.

Because every earlier AAD binds the full ID, emptying the plain column means rewriting the password envelope too, as AAD v3 under a new generation. That works only for rows already on a data key (or on the environment key with the keyring off), so the move in §6 runs after the keyring migration. The Seal v2 and item AAD floors, the Seal migration's pending counts and the operator queries in the Seal format page count AAD v3 as current, not as pending.

### 4. Search, sort and checks move into memory on the server

The API keeps its request and answer shapes, so Manager Web does not change:

- **The Vault list:** for a search or a sort by label, the API opens the owner's metadata envelopes in memory, filters and sorts them, and returns one page. Filters on `kind` and expiry, and the sort by expiry, stay in SQL first, so fewer envelopes are opened. Nothing opened is cached or stored.
- **Overview:** the five rows it shows are opened for display only.
- **The duplicate check on create and the restore conflict check:** the owner's candidate rows (same `kind`) are opened and compared in memory.
- **Site rules, the health report, the password checks against the username, the active item rules and the unpaged `GET /vault/items`:** open the metadata as they already open the password.
- **The export snapshot digest and the restore comparison's candidate digest** cover the opened metadata, so a rename between preview and download is still caught.

The cost is one AES-GCM open per item per list request: every order ends on the label, so even the default list opens every row that passes the filters, and the kind and expiry filters help only when used. Java's case folding must give the same results as the database's `lower()` and `LIKE` did, non-ASCII labels included; build step 1 tests that on a fixture Vault. Build step 1 measures the list with 10,000 items per owner on PostgreSQL and records the time. The suggestion is to accept up to about 200 ms there; if it is slower, the build stops and comes back with a measured alternative, rather than adding a search index that leaks.

No keyed search index (blind index) is added. It would let a database reader see which items share a username or URL, which is part of what this ADR hides.

### 5. The rollback anchor and the data keys

The anchor's details digest (ADR-0025) covers the plain metadata today. From this ADR it covers the metadata envelope's bytes instead, under a new details label (`keynest-anchor/v2/details`), so a list check still needs no open. Rewriting a metadata envelope under a new data key (the data key reseal, ADR-0026) updates the anchor the same way rewriting the password envelope does today. The digest now also covers `kind`, `codes_left`, `for_item` and `item_rules`, which v1 missed.

Every place that decides which data keys an owner still uses must count the metadata envelope as well as the password envelope: the job that deletes retiring data keys no envelope uses, the envelope inventory and its stale-key marks, and the choice of rows for the data key reseal. Each row's `data_key_sealed` mark covers both envelopes. Without this, a metadata envelope left on an old key would become unreadable when that key is deleted, so build step 1 tests it.

### 6. Moving existing items

- A background job, like the Seal v2 migration (ADR-0024), seals each item's metadata in its own transaction under the owner lock, empties the plain columns and records the change in the anchor. New and edited items are written sealed from the first start of this release.
- The job also rewrites the password envelope as item AAD v3 under a new generation (§3), in the same transaction, and runs only after the keyring migration has moved the row to a data key.
- Until every row is sealed, readers accept both forms. Once no row is pending, Manager raises a **metadata floor** by itself, as it does the other floors (ADR-0033 §5, T05), and from then on refuses a row with plain metadata. The floor is kept in its own file in the state directory, not in `vault-floors`, because the previous release refuses unknown lines there and would not start. `KEYNEST_VAULT_AUTOMATIC_FLOORS=false` still ignores the recorded floors, for restoring an older database on purpose.
- Migration V30 adds `metadata_envelope` and makes `label` nullable.

### 7. Rollback

The previous release reads `label`, `url` and `username` from the plain columns, which are now empty. It would show every sealed item without a name or address (passwords still open). So the rollback goes through this release first:

1. Start this release with `KEYNEST_VAULT_METADATA=plain`. It writes every item's metadata back into the plain columns, removes the envelopes, restores the full policy IDs and item AAD v2 envelopes, records the v1 anchor details again (the previous release recomputes them from the plain columns, and v2 digests would mark every item unavailable), removes the metadata floor file, and logs that it is done. The metadata floor is the one floor this mode removes, because the mode is the documented way back.
2. Stop it and start the previous release.

The operator page gives the steps, and a new test runs them against the previous release's readers. A backup file (export) needs no special step: its format does not change.

### 8. Not in this ADR

- **The owner's email, account password rules and reminder addresses.** The email is the sign-in name, looked up before any key is known; sealing it needs a keyed lookup and changes sign-in. A later ADR if wanted.
- **Passkey names.** Short owner-chosen labels; can follow the same pattern later.
- **Timing and kinds,** kept plain on purpose (§2).
- **Protection from the running server.** The zero-knowledge study.

### 9. Build order

1. **API:** V30, the metadata envelope and item AAD v3, the in-memory list, overview, duplicate and restore checks and every other reader of §4, the anchor details v2, the data-key usage scans, the migration job, the floor, the plain-again mode, events and the 10,000-item measurement. Tests: a database edit of the metadata envelope refused, an envelope moved to another item or an older generation refused, an edited plain family refused, search and sort results the same as before for a fixture Vault (non-ASCII labels included), duplicate and restore checks, the anchor, a retiring data key kept while a metadata envelope uses it, the floors counting AAD v3 as current, the floor, the plain-again mode, the keyring-off path and a restore of an older database. Security update (M-b).
2. **Policy IDs:** the plain-column families and the reminder scan on them, with the site-rules catalog reading the full ID from the sealed metadata. Security update (M-b).
3. **Docs:** the operator page (what is sealed, keyring required, the floor, rollback), the threat model T07 and T27, the roadmap. Docs only (D16, D17).

Manager Web needs no change. Each code step waits for the owner's yes before it merges.

**Build notes (December 22, 2026).**
- Steps 1 and 2 are built as one change. Item AAD v3 binds the plain family, so writing the full ID first and the family later would rewrite every item twice.
- Measured on PostgreSQL 16 with 10,000 sealed items for one owner (median of 7): a list page by label 108 ms, a text search 67 ms, a sort by expiry 101 ms, the overview 15 ms, and a new item 74 ms (its duplicate check opens the owner's items of the same kind). Within the §4 budget. CI repeats the measurement in `PostgresVaultMetadataListTimingIntegrationTest`.
- Each field is folded as PostgreSQL's `lower()` folds it (one code point at a time), so a search finds what the database's `LIKE` found; a test checks it on PostgreSQL and on H2, non-ASCII labels included. Labels sort with a root-locale collator, which puts accented letters beside their base letter, then by ID.
- The anchor's v2 details also cover the plain label, username and URL columns, which a sealed row keeps empty, and a sealed row with a value there is refused. Because the digest now covers the For link, deleting a login clears links to it through the entity rather than leaving it to the database.
- New items start with plain details until the write seals them, and a sealed row is written only with its metadata sealed for the row's generation. An edit waits in memory until the write seals it, so a flush in the middle of an edit writes no detail in the clear.
- The metadata envelope is always Seal v2. With the keyring off, the metadata is sealed whichever Seal format the installation writes passwords in; a password written as Seal v1 still moves to item AAD v3, which Seal v1 carries like any other AAD.
- The plain-again mode removes the metadata floor even with `keynest.vault.automatic-floors=false`, so a later start in the sealed mode reads the rows written back plain and seals them again instead of refusing them.

### 10. Questions for the owner, with the maintainer's suggestions (answered: all four accepted, D34)

1. **Seal the label too**, and search and sort in memory on the server (§1, §4), rather than leaving the label plain for SQL sorting. Suggestion: yes. The label usually names the bank or service, which is most of what T07 is about.
2. **Keep kinds, the recovery-code count, the link between items and all dates plain** (§2), and state it as T07's residual. Suggestion: yes.
3. **Take the domain, account and rules hash out of the plain policy ID** (§3), with item AAD v3. Suggestion: yes; otherwise sealing the URL still leaves the site's domain readable for every item under site rules.
4. **Build it now in the three steps of §9**, with rollback through the plain-again mode (§7). Suggestion: yes.

## Consequences

- A stolen database or backup no longer names the owner's banks, services, sign-in names or sites. It still shows how many items each owner has, of which kinds, and when each was made, changed and expires.
- A database writer can no longer edit or move an item's name, address or username without it failing to open.
- Search and sort cost one decryption per item per request; Vaults far larger than 10,000 items get slower lists.
- A rollback needs one run of this release in the plain-again mode first.
- Installations with the keyring off seal metadata under the environment vault key, as they seal passwords.

## Threat model

- **T07:** moves from "metadata plaintext" to "label, URL, username, item rules and policy detail sealed under the owner's data key; kinds, counts, links and timing plain". Residual: the email and account rules, timing, item counts, and anyone with both the database and the state directory, or the running server. Rating: Medium to **Low** once built, for the owner to confirm.
- **T27:** the item a recovery-codes entry belongs to is no longer named.
- **ADR-0025 residual:** a writer can no longer put an old URL or username into a row on its own, because the metadata AAD binds the generation and every edit bumps it; they can still restore a whole older row, which the anchor already catches.

## References

- ADR-0024 (Seal v2), ADR-0025 (rollback anchor), ADR-0026 (keyring), ADR-0030 (site rules), ADR-0031 (credential kinds), ADR-0033 §5 (T07).
- `docs/security/threat-model.md` rows T07 and T27.
