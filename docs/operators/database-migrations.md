# Database migration runbook

Keynest Manager uses Flyway migrations from `apps/manager-api/src/main/resources/db/migration`. Hibernate validates the resulting schema and never creates or updates it.

## Fresh database

Start Manager API with an empty H2 or PostgreSQL database. Flyway executes every migration in order before JPA starts. Startup must fail if migration or Hibernate validation fails; do not bypass either check.

## Upgrade from 0.1.1 to 0.2.0

Follow [the release notes](../releases/0.2.0.md#upgrade-from-011), which give the order, the commands and the way back. The rest of this page says what each migration changes.

## First upgrade from a pre-Flyway installation

This upgrade changes the physical session column from `token` to `token_digest` and adds referential constraints. Stored digest values and vault envelopes are not rewritten.

1. Stop every Manager API writer.
2. Back up the PostgreSQL database using the platform's verified backup/export mechanism.
3. Back up the exact `KEYNEST_VAULT_KEY_HEX` and `KEYNEST_VAULT_KEY_ID` through the operator's secret-management process, and, with the keyring on (the default), write a [keyring backup](keyring.md#keyring-backups). Do not put them in the database dump, repository, logs or support messages.
4. Confirm the target database is the intended Keynest database and contains `users`, `auth_sessions` and `vault_items`.
5. Check for orphaned rows; both results must be zero:

   ```sql
   SELECT COUNT(*)
   FROM auth_sessions s LEFT JOIN users u ON u.id = s.user_id
   WHERE u.id IS NULL;

   SELECT COUNT(*)
   FROM vault_items v LEFT JOIN users u ON u.id = v.user_id
   WHERE u.id IS NULL;
   ```

6. Start exactly one upgraded API instance. Flyway baselines the non-empty schema at V1 and applies all subsequent migrations. The current schema ends at V37; V8 introduced eligibility while retaining existing-owner access; the merged activation journey requires configured mail for new onboarding. See [account activation](account-activation.md) before upgrading. Do not start the rest of the fleet until this instance is healthy.
7. Verify migration history and column state:

   ```sql
   SELECT installed_rank, version, description, success
   FROM flyway_schema_history
   ORDER BY installed_rank;

   SELECT column_name
   FROM information_schema.columns
   WHERE table_name = 'auth_sessions'
     AND column_name IN ('token', 'token_digest', 'transport_kind');
   ```

   Expected: successful V1 baseline and V2 through V37 migration records; `token_digest` and `transport_kind` exist and `token` does not. All pre-V10 sessions have transport `BEARER`.
8. Verify that direct signup returns the documented fixed HTTP 410 and an existing owner can sign in, list, create and reveal with non-production test data. Fresh installs onboard through the explicit email activation journey only when mail is configured; do not revive direct signup as a workaround. Restore normal instance capacity only after the matching API/Web transition checks pass.

If any preflight result is non-zero or migration fails, keep writers stopped and investigate. Do not delete orphaned or encrypted rows merely to make the migration pass.

V3 adds the expiry outbox, V4 adds dispatch claim and retry fields, and V5 adds recipient verification and consent fields. V6 adds nullable account password policy configuration. Existing accounts retain the built-in policy. Database migration does not enable external delivery. V7 adds the session expiry index; see [bounded cleanup, operator settings and V6-compatible rollback](../security/controls/session-cleanup.md). Index creation can block session writes, so preserve the stopped-writer rollout and assess large installations before upgrading.

V8 adds activation eligibility and grandfathers only existing rows without claiming mailbox proof; V9 adds initially empty bounded verification state. The [activation transition and rollback](account-activation.md) takes precedence over historical V7/V2 compatibility notes below. The merged #345/#346 implementation adds the public activation journey and configured polling without another migration; deploy matching API/Web and preserve the restore invalidation below.

V10 adds explicit [session transport provenance](../architecture/decisions/ADR-0022-session-transport-provenance.md). Current issuance remains bearer-only; `BROWSER_COOKIE` is a reserved, unusable namespace. Existing digests, expiry and Vault data are retained. Bearer callers cannot authenticate or authorize fresh account transactions with a reserved row; owner-wide revocation, cleanup and restore invalidation still remove sessions across all namespaces. No cookie/CSRF mode is enabled.

V11 adds initially empty bootstrap/CSRF binding, client and admission-event tables plus a singleton serialization gate. It changes no existing session digest, owner, transport, expiry, password or Vault envelope. Current HTTP issuers remain bearer-only; neither an automatic CSRF maintenance job nor a cookie/filter/mode switch is enabled. The internal [state port](../design/browser-transport/SHARED_CSRF_STATE.md) enforces shared bounded admission and absolute expiry. A migration creates tables/indexes and a foreign key to `auth_sessions`; assess actual table size and lock behavior during the stopped-writer upgrade. The retrievable expected CSRF nonce is not an authentication credential, but still must not appear in logs, support output or CI artifacts. Protect database backups as sensitive installation data.

V12 adds `verification_challenges.session_transport`. Every pre-existing `EXISTING_OWNER` challenge is explicitly labelled `BEARER`, including one whose parent has a reserved cookie label; migration never promotes old proof to cookie authority. Signup challenges remain null/session-independent. Queued/claimed state, proof digest/TTL, recipient/client quotas, users, sessions and Vault data are preserved. Future owner-bound writes must explicitly supply one of the two supported transport labels; purpose/transport constraints refuse absent or unknown labels. The [internal binding implementation](../design/browser-transport/VERIFICATION_TRANSPORT.md) repeats exact live parent checks, while all current HTTP verification paths remain bearer-only.

**Stop every old API/worker writer before V12.** Old verification writers omit the new owner-proof field and will fail the constraint; a mixed V11/V12 verification fleet is unsupported. The column population/check can lock the challenge table: assess installation size, retain the backup/matching key and migrate with one compatible instance before restoring capacity. No actual deployment is performed by the PR. The original #362 populated H2 rehearsal used the application-style pool; the driver follow-up restores short-lived migration connections. An older H2 IN-check/closed-migration-connection behavior is tracked in [#361](https://github.com/JordyNicholas/Keynest/issues/361); physical pool-retirement failure is confirmed in an isolated running Manager. See the [accepted H2 driver fix and compatibility limits](h2-connection-lifecycle.md). The new V12 check uses CASE; old applied migrations are not rewritten.

V13 adds `installation_bootstrap` for first-owner setup (ADR-0023). An installation that already has users gets a single closed row, with no owner relabelled as bootstrapped. No other data changes.

V14 adds the nullable `vault_items.seal_version` (1 or 2), which records each envelope's Seal format for the [Seal v2 migration and format floor](seal-format.md). Existing rows stay NULL until a V14-aware build rewrites them or the migration records them. Envelopes are not rewritten by Flyway. **Run a V14-aware build on every instance before enabling the Seal migration or the floor.** An older build that updates a row does not maintain the column. The migration repairs stale rows it visits (rows still pending by their recorded format or AAD version). A row recorded as v2 whose bytes are v1 is not visited, so the startup check passes, but every read refuses that row once the floor is raised. Reads always parse the envelope itself.

V15 adds the `user_data_keys` table for per-user data keys ([keyring](keyring.md#per-user-data-keys), ADR-0026). It is empty while the keyring is off; with the keyring on, the default, a user gets a row on their first vault write. Rows are removed with their user. It changes no existing row. Once it holds rows, those items cannot be read by a build without V15, so roll back only to a build that has it, and keep the keyring file.

V16 adds the nullable `vault_items.data_key_sealed`, which records whether each envelope names a per-user data key, for the [keyring migration](keyring.md#moving-an-upgraded-installation-to-data-keys) (ADR-0026). Existing rows stay NULL until a V16-aware build rewrites them or the migration records them. Envelopes are not rewritten by Flyway. The value is bookkeeping only: reads, and the legacy floor at startup, judge each envelope from its bytes.

V17 adds `vault_items.generation`, which starts at 1 and rises whenever an item gets a new envelope, for the [rollback anchor](keyring.md#the-rollback-anchor) (ADR-0025). Existing rows get 1. A build without V17 ignores the column and does not raise it, so after rolling back to such a build and forward again, the anchor refuses every item changed in between until it is confirmed with a code.

V18 adds the `job_leases` table, one row per installation-wide scheduled job, so that only one API instance runs each job at a time (ADR-0027 §6). It starts empty and holds no user data; a binary older than V18 ignores it and runs every job itself, as before.

V19 adds `installation_claim` and `installation_fence`, one row each, for the [installation claim](keyring.md#the-state-directory) that keeps a second keyring-on instance from starting (ADR-0027 §8). The claim starts unheld. A binary older than V19 ignores both, so do not run old and new binaries against one database with the keyring on.

V20 adds `rate_limit_windows`, the client/route rate limit windows shared by every instance (ADR-0027 §2). It starts empty and holds only keyed digests, hit counts and window ends; a binary older than V20 ignores it and keeps its windows in memory, as before.

V21 adds `login_budgets` and `login_known_clients`, the sign-in budgets and known-network markers shared by every instance (ADR-0027 §3, [account throttling](../security/controls/login-throttling.md)). Both start empty: the in-memory counts and markers of the running version are not carried over, so after the upgrade every network is unknown until its next successful sign-in. They hold only keyed digests, counts and times. A binary older than V21 ignores both and keeps its budgets in memory.

V22 adds `restore_plans` and its one-row guard `restore_plan_guard`, the reviewed restore plans shared by every instance (ADR-0027 §4). `restore_plans` starts empty: a plan reviewed on the running version is lost at the upgrade and needs a new review, as after any restart before. Each row holds the SHA-256 of its ticket, the owner, a binding digest, the expiry and the plan sealed under a key derived from the ticket, never a file or a password. Rows last at most five minutes and expired ones are removed every minute. A binary older than V22 ignores both tables and keeps its plans in memory.

V23 adds `security_events`, the security events kept in the database next to their log lines (ADR-0027 §7, [security events](../security/events.md#events-kept-in-the-database-adr-0027-part-7)). It starts empty: events before the upgrade are in the log only. Rows hold the log line's fixed fields, the owner account ID of signed-in requests (and, since the December 31, 2026 fixes, of finished sign-ins) and the anchor events' fixed extra fields, never an email address, client address or secret. `account_id` has no foreign key, so writing events never locks account rows; the daily retention run removes the account ID of events whose account no longer exists and deletes rows older than `KEYNEST_SECURITY_EVENTS_RETENTION` (default 90 days). A binary older than V23 ignores the table and writes its events to the log only.

V27 adds the nullable `vault_items.item_rules`, an owner's own password rules for one item (ADR-0032). It changes no existing row, and a binary without V27 ignores it and still opens every item; follow [Rolling back the browser companion build](companion-rollback.md), including its backup option for the previous release.

**Keyring and database backups.** With the keyring on, the default since ADR-0026's first slice, the database holds per-user data keys wrapped under master keys that only the keyring file in the state directory has. A database backup alone therefore cannot open those items: keep a [keyring backup](keyring.md#keyring-backups) from after the latest rotation, stored apart from database backups, and restore a database backup as [the keyring page](keyring.md#restoring-a-keyring-backup) describes. With the [rollback anchor](keyring.md#the-rollback-anchor) on, the default with the keyring, the start after a database restore refuses with a one-time code: follow [Restoring a database backup](keyring.md#restoring-a-database-backup) there. The [rotation drill](keyring.md#the-rotation-drill) rehearses both.

## Rollback

At V12 prefer a compatible forward fix; application-only rollback to an old verification writer is unsupported. Retain the new column/check/history and all quota state. If an older binary is being considered for a separately reviewed restricted recovery, stop all writers, invalidate pending proof/session/bootstrap/CSRF authority with the matching recovery SQL, keep verification issuance/delivery off, and establish Flyway/application compatibility before starting it. Invalidation does not make old owner-proof writes schema-compatible. Do not drop constraints/history, relabel credentials/proofs or restore a database merely to undo a binary. Resume verification only with a V12-compatible writer and fresh ordinary sign-in after authority invalidation. Actual operator recovery requires its own acceptance.

Retain V11 tables, constraints, quota history and Flyway records on application rollback. Prefer a compatible forward fix; an older binary must be checked for migration-version compatibility as well as provenance/activation behavior. If browser sessions have been enabled, follow the [browser-session rollback](browser-sessions.md#switch-and-rollback-single-instance): a start with the flag off revokes browser sessions with their CSRF bindings, and bootstrap bindings. Preserve accepted-admission events/client keys so rollback cannot reset abuse quotas. Require fresh sign-in and exact browser cleanup under the accepted contract before resuming that mode.

V10-aware applications enforce provenance. A pre-V10 binary ignores it and must not run with non-BEARER rows. Prefer a compatible forward fix. If considering an otherwise compatible older bearer-only binary, stop all writers, revoke incompatible sessions and verify the non-BEARER count is zero before starting it. One start of a #461-or-later build with browser sessions off revokes them.

Also retain V10 schema/history and all activation/recovery restrictions. Never relabel reserved credentials as bearer. Since #413, the API issues browser-cookie sessions while browser sessions are enabled, and a modified database can hold other non-bearer rows, so never assume that all rows are bearer. The browser-session switch and rollback procedure is in [browser sessions](browser-sessions.md#switch-and-rollback-single-instance).


Check only counts, never export session digests for the compatibility inventory:

```sql
SELECT COUNT(*) FROM auth_sessions WHERE transport_kind <> 'BEARER';
```

A nonzero result blocks a pre-V10 application start until those incompatible sessions have been revoked with all writers stopped. This check alone does not establish compatibility with older activation or migration contracts.

Current V8/V9 applications retain signup retirement and owner eligibility on rollback. Do not deploy a pre-V8 signup handler, remove constraints/columns/history, or restore an old database merely to reopen signup. Retain the matching key and use a compatible forward fix. Restoring V9+ state requires the authority invalidation below before traffic/delivery resumes.

At the historical V7-only boundary, V7 adds only an index and is compatible with the preceding V6 application; the current V8/V9 rules above take precedence. Leave the index and migration history in place on an application rollback; deleted expired sessions were already unusable and must not be resurrected. The older V2 boundary below remains incompatible.

At the historical V2 boundary, a pre-V2 binary expects the old column name, so application-only rollback across that boundary is unsafe. Stop upgraded instances, restore the pre-upgrade database backup, restore the matching vault-key configuration if it changed independently, then start the previous version. Preserve the failed database separately for diagnosis.

## Restore authority invalidation (V9 and later)

Since #461, any start with browser sessions off (the default) does the following by itself:
- revokes every browser-cookie session, with its CSRF binding and the owner email-verification proofs bound to it;
- deletes every bootstrap binding.

That includes restored rows. Restored **bearer** sessions, pending verification proofs and delivery jobs are **not** removed by that, so the invalidation below is still required after a restore.

Restoring an older database can revive consumed verification/bootstrap state and previously revoked sessions. With **all API and worker instances stopped**, restore the intended database and its matching installation key through the normal verified mechanism. Before reopening any traffic or future delivery, run the reviewed [invalidation SQL](../../apps/manager-api/src/main/resources/recovery/invalidate-restored-authority.sql) against that intended V9+ database using the operator's approved libpq service/secret mechanism:

```bash
PGSERVICE=keynest-recovery psql --set=ON_ERROR_STOP=1 --file=apps/manager-api/src/main/resources/recovery/invalidate-restored-authority.sql
```

`keynest-recovery` is a locally configured service name, not a repository credential or a command to run against an arbitrary database. Verify its destination and run from the repository root (or use the reviewed SQL from the matching source release). This explicit transaction deletes **all** pending verification generations/jobs, **all** restored sessions, on V11+ **all** bootstrap/CSRF bindings, on V33+ **all** saved AI provider keys, on V34+ **all** run tokens, on V35+ **all** AI agent connections, on V36+ **all** agent helpers' sessions, tasks and permissions to ask and, on V37+, **every open** agent run, because the backup may hold a key, token or connection that its owner has removed since. Every device must sign in again, and owners save their AI keys, make their run tokens and approve their agents again. It preserves users/password hashes/verification history, Vault data/keys and retained rolling verification and browser-admission quota events/client keys. It performs no schema change or account creation and is not loaded automatically on startup or migration.

The script supports V9/V10 databases without any browser-CSRF tables. If any V11 state table exists, all five must exist; a partial schema refuses recovery atomically before authority is deleted. It takes exclusive locks with a five-second lock timeout and thirty-second statement timeout. Any error must abort through `ON_ERROR_STOP`; keep writers/traffic stopped, retain the failed restore separately, investigate and repeat the reviewed recovery procedure. Never bypass failed invalidation or hand-edit verification timestamps. An operator recovery is not an opportunity to reset a user's password or replace the installation key.

After successful commit, verify zero rows in `verification_challenges`, `verification_delivery_jobs` and `auth_sessions`, on V11+ in `browser_csrf_bootstraps` and `browser_csrf_sessions`, on V33+ in `account_ai_keys`, on V34+ in `run_tokens`, on V35+ in `agent_connections` and on V36+ in `agent_helper_sessions`, `agent_tasks` and `agent_ask_permissions`, on V37+ no row of `agent_runs` without an `ended_at`, then start the matching API/Web. Use counts only, without exporting credentials, nonce values or proofs. Confirm old bearer/link refusal, fresh ordinary password sign-in and readable retained Vault data before reopening the fleet. No mail probe or public signup is enabled by this script. An actual deployment requires its own stopped-writer/key-retention rehearsal; the CI evidence below is confined to a disposable PostgreSQL database.

On H2, which the script does not support, delete the saved AI provider keys of a restored V33+ database, and the run tokens of a V34+ one, with these statements, with Manager stopped:

```sql
DELETE FROM account_ai_keys;
DELETE FROM run_tokens;
```

On a restored V35+ database, also end every AI agent's connection, which a backup brings back with its token still valid:

```sql
DELETE FROM agent_connections;
```

On a restored V36+ database, also end what agent runs had set up. Permissions to ask went with the connections above:

```sql
DELETE FROM agent_helper_sessions;
DELETE FROM agent_tasks;
```

On a restored V37+ database, also end every open agent run. Past runs stay as receipts:

```sql
DELETE FROM agent_runs WHERE ended_at IS NULL;
```

### Going back to a release before V37

An earlier release starts on a V37 database and knows nothing of a run, so it hands none over. But it doesn't end one either. Before you go back, start the newer release once with `KEYNEST_AGENT_RUNS_ENABLED=false`, which ends every open run and what the next section names. If the switch was never on, there is nothing to do.

### Going back to a release before V36

An earlier release starts on a V36 database and has no routes for [agent runs](../api/agent-runs.md), so nothing of them works there. But it doesn't end helpers' sessions or permissions to ask on a password change either. Before you go back, start the newer release once with `KEYNEST_AGENT_RUNS_ENABLED=false`, which deletes all of them, and the tasks. Only the helpers' names stay. If you forgot, start the newer release once with the switch off before you turn it on again. If the switch was never on, there is nothing to do.

### Going back to a release before V35

Do the step for V36 above first. An earlier release starts on a V35 database and has no agent routes, so no agent's token works there. But it doesn't end connections on a password change either. Before you go back, start the newer release once with `KEYNEST_AGENT_TOOLS_ENABLED=false`, which ends them all. If you forgot, start the newer release once with the switch off before you turn it on again.

### Going back to a release before V34

Do the step for V35 above first. Then stop **every** instance and delete all run tokens, even if the switch is off now:

```sql
DELETE FROM run_tokens;
```

Don't skip this. An earlier release starts on a V34 database and doesn't know the table, so changing the password or signing out everywhere there doesn't end a token, and it would work again after you upgrade. Owners make new tokens after the upgrade.

### Going back to a release before V33

An earlier release starts on a V33 database and ignores the saved AI provider keys, so it may delete a data key that one still uses. Stop every instance and run `DELETE FROM account_ai_keys;` first, besides the statement above. If you forget, nothing else breaks: after you upgrade again, Keynest deletes the keys it can no longer open, and their owners save them again.

## Adding migrations

- Add a new immutable `V<version>__<description>.sql`; never edit an applied migration.
- Make data compatibility, locking, failure behavior, rollback and backup requirements explicit in the PR.
- Test fresh H2, legacy upgrade when relevant, and PostgreSQL for dialect-sensitive changes.
- Do not mix Hibernate schema mutation, `schema.sql` or manual production DDL with Flyway.

## Automated backup/restore rehearsal

`PostgresRestoreIntegrationTest` starts PostgreSQL 16 in a disposable container and Manager against a fresh source database with an ephemeral vault key. It creates an account, session and generated vault item, closes Manager to stop writers, runs `pg_dump --format=custom`, creates a separate restore database, and runs `pg_restore --exit-on-error`. Manager then starts against the restored database with the retained key and validates Flyway history and JPA mappings.

The test changes the account password and replaces prior sessions before backup, preserving envelope bytes. It adds a pending digest-only proof and internal bootstrap state to the backup, then consumes the proof in the source after backup. In a non-Web restored context it checks row counts, retained-key decryption, old-password rejection and normal sign-in, and characterizes that database rollback revives the older pending proof. All contexts then close; the test labels restored sessions as reserved cookie rows and seeds CSRF bindings through prepared SQL only. The exact reviewed recovery SQL then invalidates pending generations/jobs, every restored session, bootstrap and CSRF binding while preserving admission quotas. A second restart must have no bootstrap/CSRF authority, reject old proof/bearer, accept fresh ordinary sign-in with the retained password and decrypt the unchanged Vault envelope. Secret comparisons report only pass/fail. The dump stays inside the disposable container and is never uploaded; no operator-supplied database is contacted. This exercises the PostgreSQL recovery path, not arbitrary H2 recovery or an external anti-rollback ledger.

Run with Java 21+, Maven and Docker:

```bash
mvn -pl apps/manager-api -am -Dtest=PostgresRestoreIntegrationTest -Dsurefire.failIfNoSpecifiedTests=false test
```

`PostgresCsrfRecoveryCompatibilityTest` separately runs the same script on V9, V10 and V11 and proves partial V11 refusal preserves pre-existing authority atomically. The latest V12 dump/restore fixture uses the same script; deleting all challenges invalidates both transport labels without changing quota history. These fixtures do not issue a real cookie or exercise HTTP CSRF enforcement.

The container tests skip when Docker is unavailable. CI must execute it and record zero skips before using it as evidence. This proves the logical dump/application restore path on PostgreSQL 16; it does not prove an operator's backup storage, key escrow, TLS/network settings, packaged container deployment, point-in-time recovery or recovery-time objective. Rehearse the actual deployment separately using the first-upgrade/rollback procedure above, and retain only sanitized outcomes as release evidence.
