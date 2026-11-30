# H2 connection lifecycle — dependency candidate (#361)

## Confirmed scope

Boot 4.0.10 manages H2 2.4.240. In isolated disposable Manager tests, valid verification writes fail with that driver after a short-lived Flyway connection closes, and queued signup processing fails after Hikari physically retires its migration connections without restarting Manager. The verification store refuses with `Unavailable`; retaining a migration connection only masks the failure. This is a development-database availability regression, not evidence of a bypass or loss of Vault encryption.

H2's [issue #4302](https://github.com/h2database/h2database/issues/4302) records the matching CHECK/connection regression. Its [2.5.250 release](https://github.com/h2database/h2database/releases/tag/version-2.5.250) includes that fix. This candidate explicitly selects that released driver for Manager's runtime dependency rather than changing all Boot dependencies or rewriting applied SQL. PostgreSQL's driver, schema V12, constraint definitions, keys, envelopes and bearer-only HTTP defaults are unchanged.

## Regression evidence

`H2ConnectionLifecycleTest` migrates through short-lived connections, then admits, claims, completes and consumes both signup and owner proofs. Deliberately invalid purpose/status/outcome updates must fail with actual constraint violation SQLState 23513, rather than the old constraint-evaluation error. A separate file-backed case closes every Manager context, restarts with the same in-memory retained installation key, signs in through the retained session, decrypts unchanged Vault data and exercises verification writes.

`H2PooledConnectionLifecycleTest` queues signup through the application service, forces Hikari physical retirement, verifies a different H2 connection identity and unchanged validated Flyway history, then completes activation and ordinary sign-in. It retires connections again before new signup/owner state writes. Retirement is deterministic, without waiting for a lifetime timer; it does not claim testing arbitrary production load or timer races. No SMTP/provider or real installation is contacted. The populated V11→V12 proof migration fixture again closes its migration connections instead of keeping an H2 pool alive.

The diagnostic old-driver run executes the same three lifecycle cases with H2 2.4.240: unpooled and running-pool cases refuse verification; the file-restart control passes. This separates the defect from full-database restart behavior. `-Dkeynest.h2.version=2.4.240` exists only for reproducing this disposable negative control, not as a supported deployment rollback. Final new-driver and full-suite receipts belong to the PR; local PostgreSQL skips do not establish PostgreSQL results.

## Upgrade and recovery limits

Stop every writer before changing a retained H2 installation. Preserve a cold backup of its database and separately held matching Vault key through the operator's secret-management process. Use a V12-compatible binary and retain Flyway checksums, tables, constraints and quota history. Never drop a check, edit an applied migration, use an unchecked schema-repair script or reset verification state merely to mask this driver defect. Default H2 is in-memory; PostgreSQL remains the production path.

The file rehearsal creates and reopens a disposable database with the new driver. It verifies key-readable retained data within that version; it does **not** certify every old H2 file, a cross-driver in-place upgrade/downgrade, operator backups or actual recovery. Rehearse the intended retained-file transition separately before using it. Prefer a compatible forward fix; reverting to 2.4.240 reintroduces the confirmed lifecycle failure and is not a supported remedy. The existing [stopped-writer migration and authority invalidation rules](database-migrations.md) continue to apply.

This dependency diff requires review and approval before merge. It enables no browser-cookie issuance, public deployment, external delivery or release. H1/T01/T02/M1, #328/#338 and manual/real-email/deployment acceptance remain open.
