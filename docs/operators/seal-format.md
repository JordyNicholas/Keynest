# Seal format rollout (ADR-0024)

The Manager stores each vault password in a Seal envelope. [ADR-0024](../architecture/decisions/ADR-0024-seal-v2-envelope.md) adds Seal v2, which also authenticates the envelope header (key ID, suite, flags). This page describes the parts that exist today. The bulk migration and the format floor come in later releases.

## What runs today

- **Reads accept both formats.** Every Manager build that contains this change opens v1 and v2 rows, whatever the writer setting is.
- **Writes follow one setting.** `keynest.vault.seal-format` (environment variable `KEYNEST_VAULT_SEAL_FORMAT` in the Docker profile) is `v1` by default. With `v2`, new items, password updates and restored items are sealed as v2. Existing rows keep their format until their password changes.
- **Key ID check for v2.** With `v2`, startup refuses a `keynest.vault.key-id` that is not 1 to 255 UTF-8 bytes without NUL. The `v1` writer keeps today's rule (not blank).
- **What stays on v1.** Portable `.keynest` backups stay on Seal v1 (container profile 1), whatever the setting. The public tools demo also stays on v1.
- **Legacy rows.** Rows written before item AAD v1 (`aad_version` null) still open with their original policy ID binding. They move to item AAD v1 only when their password changes, until the migration exists.

## Turning v2 on

1. Every API instance that shares the database must run a build that reads v2 before any instance writes v2. Older builds fail on v2 rows.
2. Back up the database, and keep the vault key and key ID separately ([database migrations](database-migrations.md)).
3. Set `KEYNEST_VAULT_SEAL_FORMAT=v2` and restart. Startup fails closed if the key ID does not fit v2.

## Going back

- **Writer.** Set the format back to `v1` and restart. v2 rows written in the meantime stay v2 and still open, because reads accept both formats.
- **Binary.** A build without v2 support cannot open v2 rows. Do not roll back to such a build after any v2 write, unless you also restore a database backup taken before v2 writes began. Items changed after that backup are lost.
- **Portable export.** A `.keynest` export made on a v2-capable build stays on Seal v1, and restoring it on another build reseals each item under that build's writer setting. Owners can use it to carry items back, but it is per owner and needs each owner's file passphrase.

## Not yet covered

- **No v1 refusal (format floor).** Until every row is migrated and an operator-held floor refuses v1, a database writer can still replace a v2 envelope with an older v1 envelope of the same item.
- **Same-format rollback.** Replacing an envelope with an older envelope of the same format and item is not detected. This is an open T05 residual risk.
- **Legacy AAD evidence.** A legacy row's caller AAD is its bare policy ID.
  - Before item AAD v1, Manager resolved every item policy through the bundled registry. That registry held only the schema-validated `keynest.default.v1` (commits 74f40228 to 03c9a6c5, #68), and unknown IDs were refused. So no policy ID Manager wrote contains `/`.
  - Every v2 AAD starts with `keynest-seal/v2` and contains NUL bytes (the suite high byte and the v2.0 flags). `policy_id` is a PostgreSQL `VARCHAR`, which cannot hold NUL, so even a database writer cannot make a legacy policy ID equal a v2 AAD.
  - Therefore a v2 body re-encoded as a v1 envelope in a legacy row cannot authenticate. `LegacyPolicyIdSealPrefixTest` pins this.
