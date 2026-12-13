# Changelog

## Unreleased

- **Keyring, second slice: data key rotation by one-time code (ADR-0026, D21, #456).** `keynest.keyring.rotate-data-keys` (`KEYNEST_KEYRING_ROTATE_DATA_KEYS`, `request`, then the code) gives users new data keys: every user, or only the user named in `keynest.keyring.scope` (`KEYNEST_KEYRING_SCOPE`, `all` or a user ID). The code is bound to the scope and, like other keyring codes, is written only to `keyring/codes/rotate-data-keys.code` in the state directory, never to the log. The confirmed start marks the active keys in the scope retiring; a new background job (every `keynest.keyring.reseal.interval-millis`, default 30 seconds) reseals their items under their owners' new keys, under the owner's lock, and deletes each old key on the next pass once no item uses it. An item that does not open keeps its key and is retried in a later pass. Keys retired at the 2^28 limit are now moved and deleted by the same job, instead of staying in the database. The rotation drill in CI now rotates one user's data keys by code. With the keyring off, nothing changes. See [keyring](docs/operators/keyring.md#rotating-data-keys).

- **Browser sessions are the default where Manager Web and the API share one origin (D20, T02).** `keynest.browser-session.enabled` (`KEYNEST_BROWSER_SESSION_ENABLED`) now defaults to `auto`: browser sessions are on when `KEYNEST_BROWSER_ORIGIN` is set and off when it isn't. `true` and `false` work as before, and both Compose files now pass the two settings through. A Manager Web build without `KEYNEST_SESSION_TRANSPORT` now selects `browser-cookie` for a same-origin API path (the default `/api/v1`) and keeps `bearer` for an absolute `KEYNEST_API_BASE_URL`. A browser-cookie build whose API has browser sessions off refuses sign-in with a message that names both settings; it never falls back to a bearer. **Upgrade note:** before you deploy a new same-origin Web build, set `KEYNEST_BROWSER_ORIGIN` on the API (and list that origin in `KEYNEST_CORS_ALLOWED_ORIGINS` behind a TLS-terminating proxy), or build the Web with `KEYNEST_SESSION_TRANSPORT=bearer`. Account creation and activation links are not available in browser-session mode yet, so an installation that relies on them keeps the bearer build. Any API that has `KEYNEST_BROWSER_ORIGIN` set without `KEYNEST_BROWSER_SESSION_ENABLED` (for example after a rollback that relied on the old `false` default) changes on upgrade from clear-only mode to browser sessions fully on; set `KEYNEST_BROWSER_SESSION_ENABLED=false` explicitly to keep it off. A same-origin installation without HTTPS can't use browser sessions (the origin must be HTTPS), so it must build the Web with `KEYNEST_SESSION_TRANSPORT=bearer`. The HTTPS browser fixture now runs with the defaults on both sides. See [browser sessions](docs/operators/browser-sessions.md).

- **Keyring on by default; rotation drill (ADR-0026, #456).** `keynest.keyring.enabled` (`KEYNEST_KEYRING_ENABLED`) now defaults to `true` in the application, and so in the API image, and in both Compose files. A new installation needs no `KEYNEST_VAULT_KEY_HEX`: its first start creates the keyring in the state directory and seals every user's items with that user's own data key. The hosted Compose file no longer requires `KEYNEST_VAULT_KEY_HEX` or `KEYNEST_VAULT_KEY_ID`. An upgraded installation imports its environment key at its first start and keeps working as before; [move its items to data keys](docs/operators/keyring.md#moving-an-upgraded-installation-to-data-keys) when you are ready. **Upgrade note:** on a host without a persistent disk, set `KEYNEST_KEYRING_ENABLED=false` **before** you deploy this version, or the keyring file is lost at the next restart and, once an item is saved, every later start refuses. The private test deployment on Render already sets it; a service created before that line was added to the guide must add it first. CI now runs the ADR-0026 rotation drill, its two rollback variants and the upgrade drill (`KeyringRotationDrillTest`), checks the keyring file's owner and mode in both Compose smokes, and checks that an item opens after an API restart with the keyring volume. The operator page has the [same drill](docs/operators/keyring.md#the-rotation-drill) to run by hand.

- **Keyring, first slice: keyring backup and restore (ADR-0026, #456).** With the opt-in keyring on, `keynest.keyring.backup=<path>` (`KEYNEST_KEYRING_BACKUP`) writes the keyring file encrypted with Argon2id and Seal v2 under a passphrase read from `KEYNEST_KEYRING_BACKUP_PASSPHRASE_FILE`, then stops the start. The backup goes only to a new file outside the state directory, with mode `0600`, and is read back and opened before it is reported. `keynest.keyring.restore` (`KEYNEST_KEYRING_RESTORE`), with `keynest.keyring.restore-from` (`KEYNEST_KEYRING_RESTORE_FROM`), restores a backup as a one-time code action, also when the keyring file was lost: it merges the backup with the current keyring, brings back key bytes removed after retention, completes a rotation made after the backup when no keyring file is in place, refuses while stored data still needs a missing master key, and gives the keyring a new epoch so every earlier code stops working. A state directory backup copied back after a later rotation is still refused at startup; move its keyring file aside and restore a keyring backup instead. With the keyring off, nothing changes. See [keyring](docs/operators/keyring.md#keyring-backups).

- **Keyring, first slice: manual master key rotation (ADR-0026, #456).** With the opt-in keyring on, an operator can now rotate the master key. Each step is confirmed with a one-time code: a start with `keynest.keyring.rotate=request` (`KEYNEST_KEYRING_ROTATE`) writes the code to `keyring/codes/rotate.code` in the state directory and stops, and a start with the code rotates. Codes are never logged or shown in errors, work only until the next keyring operation and are refused once used. A rotation activates the pending master key, generates the next one and re-wraps every data key in batches before the API serves requests; the old key is retired only when every row unwraps with the new one, and every start re-wraps rows that came back from an older backup. When no confirmed backup of the state directory holds the next key, a second code is needed (`KEYNEST_KEYRING_ROTATE_UNBACKED`). `keynest.keyring.backup-confirmed` (`KEYNEST_KEYRING_BACKUP_CONFIRMED`) records a backup the same way. Retired keys lose their bytes after `keynest.keyring.retired-retention` (`KEYNEST_KEYRING_RETIRED_RETENTION`, default `365d`), never while a stored data key still names them. The keyring file is now written in format version 2, which earlier Keynest versions refuse; version 1 files are still read. A state directory backup copied back after a later rotation is refused at startup until the keyring restore command arrives in the next step, so back up after every rotation. With the keyring off, nothing changes. See [keyring](docs/operators/keyring.md#rotating-the-master-key).

- **Keyring, first slice: moving stored items to data keys (ADR-0026, #456).** Two new opt-in settings finish the move of an upgraded installation off the environment key. `keynest.keyring.migration.enabled` (`KEYNEST_KEYRING_MIGRATION_ENABLED`) needs the keyring on and `keynest.vault.seal-format=v2`; it makes new items use per-user data keys at once and lets the existing Seal migration move every stored row in one step to Seal v2, item AAD v1 and its owner's data key, in batches that survive restarts. `keynest.keyring.legacy-floor=refuse` (`KEYNEST_KEYRING_LEGACY_FLOOR`) needs `keynest.vault.seal-floor=v2` and refuses startup while any item still uses the legacy key; once raised, the legacy key is no longer used (it stays in the keyring file for now), reads under it are refused, and `KEYNEST_VAULT_KEY_HEX` is no longer read. A migration start also moves rows wrongly recorded as on a data key. A new column, `vault_items.data_key_sealed` (Flyway V16), tracks the migration's progress. Both settings are off by default, and with the keyring off nothing changes. See [keyring](docs/operators/keyring.md#moving-an-upgraded-installation-to-data-keys).

- **Keyring, first slice: per-user data keys (ADR-0026, #456).** With the opt-in keyring on, each user now gets an own 256-bit data key on their first vault write, stored wrapped under the keyring's active master key in a new table, `user_data_keys` (Flyway V15), and removed with the account. On a new installation, or once no item uses the legacy key, every new or changed item is sealed with its owner's data key, always as Seal v2; an upgraded installation keeps writing with the legacy key until the migration step. Encryptions are counted per key, and the write after 2^28 retires the key and starts the user's next one. Reads look a data key up only among the item owner's own keys, so an item naming another user's key, a master key or a malformed key ID is refused. Unwrapped keys live only in a bounded memory cache (`keynest.keyring.cache.max-entries`, default 1024, and `keynest.keyring.cache.idle-timeout`, default 10 minutes, swept once a minute). A new installation no longer needs `KEYNEST_VAULT_KEY_HEX` with the keyring on. Once data keys exist, a missing keyring file refuses startup even with the environment key set, a keyring file that lacks a master key wrapping a stored data key refuses startup, turning the keyring off is refused, and new items never go back to the legacy key. With the keyring off, nothing changes. See [keyring](docs/operators/keyring.md#per-user-data-keys).

- **Keyring, first slice: the state directory and the keyring file (ADR-0026, ADR-0025 part 2, #456).** A new opt-in setting, `keynest.keyring.enabled` (`KEYNEST_KEYRING_ENABLED`), keeps the vault key in a keyring file, `keyring/keyring.v1`, in the Keynest state directory (`keynest.state-dir`, `KEYNEST_STATE_DIR`). It stays **off by default** until the last step of the slice, and with it off nothing changes. When on, startup checks the directory (owner-only, owned by the API user, POSIX, not a link), takes a single-instance lock on `state.lock`, and writes files atomically with mode `0600`. The first start creates an active and a pending master key and imports `KEYNEST_VAULT_KEY_HEX` as the legacy key. Later starts use the keyring copy: a changed environment key refuses startup, a removed one is fine. Vault rows with no keyring file and no environment key, a damaged keyring file, a colliding legacy key ID and a demo-marked key under `prod` all refuse startup; a damaged file is never regenerated. The API image now creates `/var/lib/keynest/state` (uid 10001, mode `0700`) and both Compose files mount a `keynest_state` volume there. The Render test deployment keeps the keyring off. See [keyring](docs/operators/keyring.md).

- **Keyring, first slice: wrapping per-user data keys (ADR-0026, #456).** A new `DataKeyWrapping` wraps a 256-bit data key as a Seal v2 envelope under a master key, bound to its user and data key ID, and `KeyringKeyIds` checks the `mk:` and `dk:` key IDs. Known-answer vectors come from a new independent generator, `scripts/generate-data-key-wrap-vectors.py`, and negative tests cover a key moved to another user, a relabelled key, wrong key kinds on both paths, an unknown master key, malformed input and every single-bit flip. Nothing calls it yet; the API's behavior and stored data are unchanged.

- `POST /api/v1/tools/hash-password` with a missing or null `password` now answers `400` instead of failing with `500`; the request is refused before it takes a hashing slot (#434).

- **Browser sessions: clearer Vault failures (#435).** In browser-cookie builds, a Vault load, reveal, delete, create or save refused for a stale CSRF value (`403 browser_csrf_*`) now refreshes the tab's session presentation once, under the existing Web Lock, and asks the user to try again instead of pointing at deployment permissions. In both bearer and browser-cookie builds, a `401` on those requests now signs the tab out and returns to sign-in, as Overview and the export and restore dialogs already do. Server-side CSRF and session enforcement are unchanged, and nothing is retried automatically.

- **Web development dependencies: nine scan findings cleared (#439).** Five are fixed by upgrades: `cross-spawn` 7.1.1, `minimatch` 11.0.10 and `css-what` 8.1.0 (under Angular's `beasties` critical-CSS inliner). No compatible fix exists for the other four, so they are accepted as development-only until January 15, 2027: three more `tar` 7.5.24 advisories, under the same conditions as #381, and `glob` 7.2.3 in the Karma test runner (#478). The production Web build output is byte-identical before and after. New compatibility tests check that the MCP SDK resolves the patched `cross-spawn` and runs a child process with it, and that `beasties` still keeps used CSS rules and drops unused ones with `css-what` 8.

- **Web sign-in waits for a starting API (#467).** When a host answers in the API's place while the API starts or wakes (a non-JSON 502, 503 or 504, or a non-JSON page), the sign-in form says Manager is starting up and polls the public health check for at most 100 seconds instead of showing "Could not connect". It sends the sign-in once more, at most once per attempt, only when the first one most likely never reached the API: a bearer login answered by a non-JSON 503 or page, or a browser-session bootstrap that failed before the password was sent. Otherwise (a 502 or 504, or any host page in answer to the browser-session login) it waits but asks the owner to sign in again. The API's own JSON answers, network errors and timeouts keep their current messages.

- **Vault selection bar (#468, first part).** While Vault items are selected, a bar stays in view at the top of the Vault with the count, **Export selected** (opens Export with *Selected items* chosen) and **Clear selection**. It replaces the passive "N selected for export" line. Batch delete is still open on #468.

- Manager Web: the export and restore passphrase fields are now marked `autocomplete="one-time-code"`, which Chromium's password manager excludes from saving, so that Chrome and Edge stop offering to save a backup passphrase as the Keynest account password (#466; still to be confirmed in a real browser). They also carry the opt-out attributes of common password-manager extensions. The account-password fields in both dialogs are now `autocomplete="current-password"`, like the sign-out dialog. Form controls in the export and restore dialogs, the Vault browse controls and the page-size control all have an `id` or `name`, for the DevTools form-field warnings recorded on #466.

- `scripts/vercel_proxy_config.py --stage` now also rewrites the exported folder's `.vercelignore` without negations, so a Vercel command-line upload from Windows keeps the default policy file (#469). `--api-origin` is optional: without it, only `.vercelignore` is rewritten, for the first deploy in the [test deployment guide](docs/operators/test-deployment.md).

- **Private test deployment guide** ([docs/operators/test-deployment.md](docs/operators/test-deployment.md)). It covers:
  - Vercel, Render and Supabase, with Vercel forwarding `/api/v1` to the API so the browser sees one origin;
  - the ingress checker;
  - the browser-session switch, rollback and rollback check;
  - a walkthrough checklist and how to record the evidence for #278.

  A new helper, `scripts/vercel_proxy_config.py`, adds that proxy to the `vercel.json` of a revision exported outside the repository. It also keeps the Web security headers off proxied API responses and stops CDN caching of them. Its tests run in CI.

- **Browser sessions: revocation on a flag-off start (#461).** Starting the API with `KEYNEST_BROWSER_SESSION_ENABLED=false` now revokes every browser session (with its CSRF binding and any owner email-verification proof bound to it) and every bootstrap binding before it accepts requests, and logs only counts. Bearer sessions and admission quota history are kept. The operator page now has the [switch and rollback procedure](docs/operators/browser-sessions.md#switch-and-rollback-single-instance) for a single instance.

- The local development Compose file passes the Seal v2 rollout settings through (`KEYNEST_VAULT_SEAL_FORMAT`, `_FLOOR`, `_MIGRATION_ENABLED`, `_MIGRATION_BATCH_SIZE`, `_MIGRATION_INTERVAL_MILLIS`). All default to today's behavior. [Seal format rollout](docs/operators/seal-format.md#local-smoke-run-development-compose) has a step-by-step local smoke run (#449).

- Seal v2 migration and format floor (ADR-0024 slice 4, #450), both off by default.
  - `keynest.vault.seal-migration.enabled` (`KEYNEST_VAULT_SEAL_MIGRATION_ENABLED`, requires the v2 writer) moves every vault row to Seal v2 with item AAD v1 in bounded batches. Each row is a transaction of its own under the owner lock, and legacy policy-ID rows move to item AAD v1. Progress lives in the rows (new column `vault_items.seal_version`, Flyway V14), so restarts continue where they stopped. Rows that fail are counted, kept unchanged and retried.
  - `keynest.vault.seal-floor=v2` (`KEYNEST_VAULT_SEAL_FLOOR`) refuses v1 envelopes on every read, requires the v2 writer, and stops startup while rows are pending.
  - Export and restore suites also run with the v2 writer.
  - `VaultSealRolloutRehearsalTest` rehearses the rollout and the database-backup restore with a raised floor across real API starts.
  - [Seal format rollout](docs/operators/seal-format.md) has the operator procedure.

- Manager reads Seal v1 and v2 vault rows and can write v2 behind `keynest.vault.seal-format` (`KEYNEST_VAULT_SEAL_FORMAT`), which defaults to `v1` (ADR-0024 slice 3, #447).
  - With `v2`, startup requires a key ID of 1 to 255 UTF-8 bytes without NUL.
  - New items, password updates and restored items follow the setting. Existing rows keep their format until their password changes.
  - Portable backups and the tools demo stay on v1.
  - Tests cover mixed v1/v2/legacy rows under both writer settings, a tampered v2 header, a v2 envelope moved between items, the key-ID rule and the legacy `policyId` prefix evidence.
  - [Seal format rollout](docs/operators/seal-format.md) documents rollout order, rollback limits and what is not yet covered (migration, format floor).

- `keynest-seal` implements Seal v2 suite `0x0001` (ADR-0024 slice 2, #445). It is provisional library API until D6 and not used by Manager, and `seal` still writes v1.
  - The new methods are `sealV2`, `openV2`, `rewrapToV2`, `rewrapV2`, `fingerprint(SealV2Envelope)` and a version-detecting `open(bytes, key, aad, allowedFormats)`.
  - The header (version, suite, flags, key ID and extensions) is authenticated together with the length-framed caller AAD.
  - Malformed input, a version the caller did not allow, or a key ID outside the format gets one fixed `SealFormatException`. A wrong key, AAD or tampered byte gives one `SealAuthenticationException`.
  - Six fixed-nonce v2 known answers come from the independent `scripts/generate-seal-v2-vectors.py`.
  - Negative tests flip each of the 8 bits in every byte of every vector, refuse each malformed header the ADR lists, and check that substitution between versions fails authentication.
  - The v1 known answers are unchanged.

- Seal v1 now has fixed-nonce known-answer vectors (ADR-0024 slice 1, #443). Eight synthetic vectors, written by the independent `scripts/generate-seal-v1-vectors.py` (Python `cryptography`, no Java), are checked byte for byte through the `KeynestSeal(SecureRandom)` seam: envelope bytes, fingerprint, parsing, opening and refusal of a wrong key, AAD, nonce, ciphertext or tag. They cover no AAD, empty AAD, a legacy `policyId` AAD, opaque binary AAD, multi-block Unicode plaintext, and empty, 255-byte and 300-byte key IDs (both bytes of the 16-bit length), and must stay byte-identical through the Seal v2 rollout. Seal v1 code and format are unchanged; run `python3 scripts/generate-seal-v1-vectors.py --check` to re-verify the file.

- With browser sessions enabled, `POST /api/v1/browser/password` and `POST /api/v1/browser/logout-all` serve password change and signing out all devices for the cookie session (#413 slice 8c), as the cookie runtime contract defines.
  - Both routes need the session cookie, its CSRF value, the exact Origin and the current password.
  - Password change replaces the hash, revokes every prior session and issues a fresh session cookie with a new CSRF value.
  - Logout-all revokes every session of the owner and expires the cookies.
  - A wrong password gets `403` `browser_password_incorrect`.
  - The browser-session Web build now offers both under the cross-tab lifecycle lock, so every owner operation except account creation now works in browser-session mode.
  - The HTTPS fixture changes the password and signs out all devices with two tabs open.
  - Bearer routes are unchanged.

- With browser sessions enabled, owner email verification (`POST /account/email-verification/request` and `/confirm`) also accepts the CSRF-checked session cookie (#413 slice 8b). It uses the typed browser path: the request proves the current password, and the proof can be confirmed only by the exact browser session that requested it. The browser-session Web build now offers "Verify email" when the session reports an unverified mailbox, and it confirms owner links opened in any tab of that browser. Account activation links stay unavailable in this mode, and password change and signing out all devices stay bearer-only.

- With browser sessions enabled, the account password policy (`GET`/`PUT /account/password-policy`) and AI explanations (`POST /ai/policy/explain`) also accept the CSRF-checked session cookie (#413 slice 8a). The controllers read the owner from central authentication, and bearer behaviour is unchanged. The browser-session Web build now shows the password policy and AI settings, and the password tools link to them. Email verification, password change and signing out all devices stay bearer-only.

- With browser sessions enabled, Vault export (`/vault/exports/preview`, `/download`) and restore (`/vault/restores/preview`, `/apply`) also accept the CSRF-checked session cookie (#413 slice 7). They use the typed browser paths. Export download proves the account password and re-checks the exact session and credential before encrypting and before writing. A restore plan is bound to the session that previewed it, so another session of the same owner, a bearer or another owner gets `409`. Restore apply proves the password and re-checks the session inside the writing transaction. Bodies, limits, codes and the `.keynest` format are unchanged. The browser-session Web build now offers Export and Restore. The HTTPS fixture exports and restores from the page. Bearer behaviour is unchanged.

- With browser sessions enabled, Vault item create, edit/rotate and delete (`POST /vault/items`, `PUT /vault/items/{id}`, `DELETE /vault/items/{id}`) also accept the session cookie, under the same CSRF, Origin and Fetch Metadata checks as the reads (#413 slice 6). `GET /tools/policy`, `POST /tools/validate` and `POST /tools/generate` take the owner from the session only when `X-Keynest-CSRF` is sent, so a cookie alone still gets the built-in policy, and a wrong CSRF value is refused (`403`). The browser-session Web build now adds, edits, rotates and deletes items and uses the account policy in the password tools; export, restore and account settings stay hidden. The HTTPS fixture adds, renames and deletes an item through the cookie Web and checks the result with a bearer. Bearer behaviour is unchanged.

- CI now runs an isolated HTTPS browser fixture for opt-in browser sessions (#413). It checks real `__Host-` cookie attributes, no-store, refusal of hostile Origins and form submissions, CSRF on every use, cross-tab sign-out, ordering of a delayed sign-in answer, the clear route, bounded maintenance and the rollback mode. Bearer browser paths are re-run with the mode on and in rollback mode. Nothing in the shipped Compose files changes. The fixture found that rollback-mode `/browser/clear` was refused by CORS behind a TLS-terminating proxy; it now accepts the configured origin there, and only there.

- Add `POST /api/v1/browser/clear`, which expires a browser's Keynest cookies and revokes a presented bootstrap without signing anyone in or out (a live session gets `409`). It is also served alone when browser sessions are disabled but `KEYNEST_BROWSER_ORIGIN` is still set, for rollback. Because of that, a set but non-canonical `KEYNEST_BROWSER_ORIGIN` now stops startup even while the flag is `false`; unset it if it is not used. `KEYNEST_BROWSER_SESSION_MAINTENANCE_DELAY` must be an ISO-8601 duration from `PT1S` to `PT1H`. Expired browser session state is now removed by a scheduled task, in batches of at most 200 rows every 30 seconds (`KEYNEST_BROWSER_SESSION_MAINTENANCE_DELAY`). In browser-session builds, the setup page can clear refused cookies, and a re-check that finds the same session no longer resets open pages (#413).

- Add an opt-in Manager Web browser-session mode, selected at build time with `KEYNEST_SESSION_TRANSPORT=browser-cookie` (default `bearer`; it needs the same-origin API path). The Web then signs in through the API's browser session routes, keeps no credential in storage (any bearer left by an earlier build is removed), holds the CSRF value in memory, serializes sign-in, discovery and sign-out across tabs with Web Locks and announces changes with fixed BroadcastChannel notices. Uncertain results are never retried automatically. Features whose API routes do not accept browser sessions yet are hidden with "Not available in browser-session mode yet." Bearer builds are unchanged (#413).

- With browser sessions enabled, Vault reads and reveal (`GET /vault/items`, `GET /vault/items/{id}`, `POST /vault/items/{id}/reveal`, `GET /vault/overview`, `POST /vault/items/search`) also accept the session cookie. Every use needs the session's CSRF header and must come from the configured origin, with same-origin Fetch Metadata when the browser sends it (`403` otherwise), and central authentication resolves the session fresh on each request. Every other owner route still needs a bearer, so a cookie there gets `401`. Bearer behaviour is unchanged, and nothing changes while the flag is off (#413).

- Project board sync no longer marks an umbrella issue Done when a slice PR that says `Refs #<n>` merges (#420).

- The PR lifecycle workflow no longer appends `Closes #<n>` when the PR explicitly says `Refs #<n>` (or `Ref`, `Part of`, `Relates to`), so slice PRs no longer close their multi-PR issues on merge (#418).

- Add opt-in browser cookie session routes behind `KEYNEST_BROWSER_SESSION_ENABLED` (default `false`, exactly `true` or `false`) and a validated canonical HTTPS `KEYNEST_BROWSER_ORIGIN`: `/api/v1/browser/bootstrap`, `/login`, `/session` and `/logout`. They use `__Host-` cookies, and every use of a bootstrap or session cookie needs its CSRF header; only the first bootstrap is exempt. Responses never carry a credential. When enabled, ambiguous credentials (a browser cookie with `Authorization`, or on `/api/v1/auth` routes) are refused with `400`, the browser routes get no cross-origin grant, and sign-in and sign-out are recorded as security events. While the flag is off these paths stay unknown routes and bearer behaviour is unchanged. Cookie authority on Vault routes and the Web cookie mode are later slices; no shipped configuration enables this (#413).

- Make the authenticated CSP browser fixture wait, before clicking, until a hit-test at the element's centre reaches it. This applies to the rotation "Generate replacement" button, the rotate link and the reveal actions. Disclosures open with a clipped height transition, so a click at a stable but still-covered centre could miss (#328 `ROTATION_GENERATE_VALUE_ACTION_NOT_OBSERVED`; restore reveal suspected). A Chrome check in `test:build-config` reproduces the miss and proves the wait avoids it. The click diagnostics add a `COVERED` category. This changes test fixtures only.

- Document post-quantum readiness. Threat model T22 covers "harvest now, decrypt later" on TLS, including Keynest's own outbound connections. The ingress guide shows how to offer and check hybrid `X25519MLKEM768` key exchange. Roadmap decision D11 requires a post-quantum or hybrid option for any new public-key use, or a recorded migration path where no interoperable option exists yet. The M2 Seal v2 decision must be crypto-agile. Argon2id, AES-256-GCM and SHA-256 are unchanged (#415).

- Remove the HTTP-edge package cycle in Manager. `ApiPaths`, `ClientIpResolver` and `BoundedJsonBody` move to a new leaf package `http`. The edge wiring configuration (central authentication, response headers, CORS) moves from `config` into `api`. ArchUnit now requires every Manager package to be cycle-free with no exclusions, keeps feature types away from `api`, and keeps `config` a leaf. No route, status or authentication behavior changes (#393).

- Exercise first-owner setup in the packaged and hosted Compose smoke on PostgreSQL. The smoke reads the logged setup token, creates the owner, signs in and stores a first Vault item without editing the database, and reports the elapsed time since the smoke started (#399).

- Read the sign-in and first-owner setup bodies with a bounded parser: bodies above 400 KiB, declared or chunked, return `413 REQUEST_TOO_LARGE` after at most 400 KiB + 1 byte is read, and anything other than a JSON object of the expected string fields returns `400 LOGIN_INVALID_REQUEST` or `400 BOOTSTRAP_INVALID_REQUEST` instead of Spring's generic error. Successful requests and responses, and the generic `401` for absent or wrong credentials, are unchanged. Both routes now refuse unknown fields and non-string values, which were previously ignored or coerced. Closed setup answers `410 BOOTSTRAP_CLOSED` to every request without reading the body, as ADR-0023 requires (#405).

- Add a development-only log mail transport (ADR-0023 §5): with the new `dev` profile, verification links are written to the API log instead of being mailed, so signup and email verification can be tried locally without SMTP. The API refuses to start with it unless `dev` is active, `prod` and `production` are not, no SMTP setting is set and the Web origin is loopback HTTP; it logs a warning banner on every start. No shipped deployment file activates it. AGENTS.md gains the second named log exception (#399).

- Keep password capacity for signed-in owners during anonymous floods: login, signup activation, first-owner setup and the public password tools now use only the unreserved hashing slots, at most one at a time per client (IPv6 by /64), while signed-in password work may use every slot but at most two per owner. Adds `KEYNEST_PASSWORD_HASHING_RESERVED_AUTHENTICATED` (default 1) and `KEYNEST_PASSWORD_HASHING_UNAUTHENTICATED_PER_CLIENT` (default 1, 0 disables). Full budgets still return 503; limits remain process-local. See [availability](docs/security/controls/availability.md) (#395).

- Add a Manager Web `/setup` page for first-owner setup: paste the token from the API log, choose the owner email and password, and the page creates the owner once and signs in. A closed or used setup shows why and never retries automatically. See [first-owner bootstrap](docs/security/controls/first-owner-bootstrap.md) (#399).

- Let a fresh installation create its first owner without mail or database edits: while no account exists, the API writes a one-time setup token to its log, and `POST /api/v1/auth/bootstrap` with that token creates the owner once (V13 `installation_bootstrap` claim row). The owner starts with an unverified email; every later account still needs verified activation. `KEYNEST_BOOTSTRAP_ENABLED=false` turns it off. See [first-owner bootstrap](docs/security/controls/first-owner-bootstrap.md) (#399).

- Accept two `tar` 7.x advisories published on December 2 (GHSA-9hmx-4f52-v64x / CVE-2026-140231, GHSA-xm6h-2993-3ch9 / CVE-2026-140230: memory exhaustion while extracting crafted archives) under the same development-only conditions and January 15, 2027 expiry as the first 17. Only tar 8 fixes them, and no Angular CLI dependency uses tar 8 yet. See [accepted findings](docs/security/dependency-scanning.md#accepted-findings) (#381).

- Stop targeted sign-in lockout from blocking the owner's usual networks: failures now count per account and network as well as per account, and the account-wide cooldown refuses only networks without a previous successful sign-in. The guessing bound for unknown networks is unchanged; a success no longer resets the account-wide count. Adds `KEYNEST_LOGIN_THROTTLE_KNOWN_CLIENT_TTL_SECONDS` (default 30 days, 0 disables) and `KEYNEST_LOGIN_THROTTLE_MAX_KNOWN_CLIENTS` (default 10000); `KEYNEST_LOGIN_THROTTLE_MAX_ENTRIES` now bounds each of two tables. Limits remain process-local. See [sign-in throttling](docs/security/controls/login-throttling.md) (#395).

- Accept ADR-0023 (first-owner setup token and development-only log mail transport). No behavior changes yet; implementation follows in focused PRs. See [ADR-0023](docs/architecture/decisions/ADR-0023-first-owner-bootstrap.md) (#399, #402).

- Propose ADR-0023: create the first owner once per installation with a one-time setup token written to the server log, and a log mail transport limited to local development. No behavior changes yet; ADR-0021's verified-email rule stays in force for every later account. See [ADR-0023](docs/architecture/decisions/ADR-0023-first-owner-bootstrap.md) (#399).

- Add a proposed design for sign-in availability: count failures per account and network, keep today's account-wide limit for unknown networks while still admitting previously successful ones, and reserve password-work capacity for signed-in operations. No behavior changes yet. See [the design](docs/design/login-availability/DESIGN.md) (#395).

- Add ArchUnit rules that keep Manager domain packages free of cycles (excluding the HTTP and configuration edge, tracked in #393), stop `ai`, `notification` and `auth` from depending on `vault`, and allow only controllers in feature packages to use `api` types. Test-only; no runtime change. See [architecture gates](docs/contributing/quality/architecture.md) (#392).

- Adopt the December 2 roadmap proposals (M1 closeout, Track C / Phase 7B, the M2/M3 re-scoping and the capacity split) and record the maintainer decisions D1–D10: wire the cookie transport as one flagged slice and pause new internal-only browser layers, use a one-time setup token for first-owner bootstrap, promote TOTP into M2, self-hosted only, and the policy-intelligence positioning. No application behavior changes; each item still needs its own reviewed PR. See [roadmap §7](docs/contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions) (#390).

- Record the December 2 maintainer handover to the implementation agent and the merge classes it applies: every PR is tested and validated by a dedicated review agent before merge; major changes also need a recorded maintainer decision. See [merge classes](docs/contributing/pull-requests.md#merge-classes) (#387).

- Judge dependency-scan findings against an exact, expiring list of accepted advisories instead of failing on every finding. The 17 development-only `tar` 7.x advisories (#381) are accepted until January 15, 2027; any other finding, a runtime-scope instance, a version outside major 7, an expired or stale entry, or a scanner error still fails the check. The scanner report is unchanged. See [accepted findings](docs/security/dependency-scanning.md#accepted-findings) (#397).

- Add internal typed native export preview/download, sharing bounded source snapshots, password/container capacity and synchronous output cleanup with the existing bearer endpoints; cookie HTTP wiring remains pending (#380).

- Add internal typed browser owner-verification requests/confirmation with shared password admission and fresh transaction/final-authority checks; HTTP wiring remains pending (#378).

- Add internal typed browser password replacement with shared admission, atomic session/CSRF rotation and committed grant custody; HTTP wiring remains pending (#374).

- Add internal fresh typed owner-password proof and owner-wide revocation, sharing the bearer operation permit and retaining transport checks; browser HTTP wiring remains pending (#372).

- Add unregistered browser HTTP admission, strict bounded lifecycle bodies and committed-grant cookie delivery components under #370; public authentication remains bearer-only.

- Share account/password admission between bearer sign-in and an internal browser facade, and compose maintained bootstrap CSRF before lazy body/password work. Generate the session nonce only inside admitted issuance; HTTP remains bearer-only. See [sign-in composition boundaries](docs/design/browser-transport/SIGNIN_COMPOSITION.md).

- Add internal atomic browser-session issuance from a consumed bootstrap, fresh verified owner/hash snapshot and managed nonce port, returning a committed single-delivery credential handle. Harden shared CSRF parameter binding against TRACE exposure; current HTTP remains bearer-only. See [transaction and custody boundaries](docs/design/browser-transport/ATOMIC_BROWSER_ISSUANCE.md).

- Add an internal, unwired authenticated-session resolver that checks exact transport, fresh eligible-owner state and absolute expiry independently of stale JPA/transaction snapshots. Keep bearer-only HTTP and issuance unchanged; see [the resolver contract](docs/design/browser-transport/AUTHENTICATED_SESSION_RESOLVER.md).

- Pin Manager H2 to 2.5.250 to preserve verification writes after migration connections close or pooled physical connections are replaced. Retain all applied migrations and CHECK constraints; see [H2 lifecycle and compatibility limits](docs/operators/h2-connection-lifecycle.md).

- Add V12 initiating-session transport to owner-verification proofs, explicitly preserving existing proofs as bearer and signup as session-independent. Recheck live owner/digest/transport at delivery, consumption and final mutation, including refreshing cached JPA session state; retain bearer-only HTTP behavior. Stop old verification writers before upgrading; see [compatibility and forward-fix rules](docs/operators/database-migrations.md).

- Add an unwired CSRF framework adapter using Boot-managed Spring Security Web, with non-allocating deferred reads, explicit-only generation, maintained XOR masking/comparison, a single bounded header and request-scoped value custody. No cookie/authentication route, filter registration or mode switch is enabled. See [scope and remaining gates](docs/design/browser-transport/FRAMEWORK_CSRF_ADAPTER.md).

- Add V11 internal shared bootstrap/CSRF state with bounded admission, quotas, expiry and owner-transaction binding. Extend stopped-writer restore invalidation to clear this state while preserving quota history and account/Vault data; retain V9/V10 recovery compatibility. Cookie issuance, HTTP CSRF enforcement and operator opt-in remain separate implementation work. See [state scope](docs/design/browser-transport/SHARED_CSRF_STATE.md) and [migration/recovery](docs/operators/database-migrations.md).

- Add V10 explicit bearer-session provenance with a reserved, unusable browser-cookie namespace. Reject reserved rows at bearer authentication, fresh account transactions and bound verification delivery/consumption; retain owner-wide revocation, cleanup and recovery across all namespaces. Existing sessions/data remain usable. Cookie issuance/CSRF remains separate; see [upgrade and rollback](docs/operators/database-migrations.md).

### Changed

- Add email-only signup, explicit verified activation followed by ordinary sign-in, and fresh-password/same-session legacy owner verification. Strict bounded no-store API routes and transient fragment custody accompany configured post-readiness TLS mail delivery with no replay of claimed work. Missing/invalid SMTP preserves existing-owner access and keeps onboarding unavailable. Bundle the existing fonts locally under OFL and deliver the Web artifact with no-store responses. See [API/Web behavior](docs/api/account-verification.md) and [mail configuration/limits](docs/operators/verification-mail.md).

- Add V8 eligibility and V9 digest-only verification/quota/reference-job state, owner-ordered activation/confirmation/logout and explicit stopped-writer restore-authority invalidation. Direct signup remains HTTP 410; no new unverified-account bypass, account recovery, session transport or key/envelope change is introduced. See [transition and rollback](docs/operators/account-activation.md). This is an unreleased signup API compatibility change, not a new release or real mailbox acceptance claim.

- Randomize Java-generated password category positions with Fisher–Yates before policy validation, preserving requirements, exclusions and bounded retries.

- Add current-password-confirmed account password change with atomic hash/session replacement, preserved Vault data, and fresh sign-in handling for uncertain responses.

- Add password-confirmed sign-out across all account sessions, including the current browser, with coordinated sign-in issuance, no automatic retry and unchanged Vault data.

- Clean expired sessions in bounded scheduled batches, preserving active sessions; add the V7 expiry index and documented upgrade/worker limits.

- Add central default-deny API authentication and explicit handler-access inventory, retaining public/optional tool contracts, owner checks, CORS and bulk-operation reauthentication.

- Add bounded per-process sign-in failure/cooldown admission by normalized email across client IPs, with in-flight serialization and generic retry guidance. Document targeted-lockout, full-table, restart and replica limits.

- Remove the unknown-account login verification shortcut by using one prepared dummy hash through the existing Argon2 capacity budget; registration enumeration remains separate hardening work.

- Bind production Web CSP to the compiled API destination, add mandatory Web framing/referrer/MIME response headers and verify emitted policies with browser framing and real split-origin API tests.

- Apply a shared API response-header baseline across successful, rejected, preflight and servlet error responses; preserve cache/CORS behavior and document operator-managed HTTPS/HSTS. Web CSP and browser session transport remain separate hardening work.
- Add dry-run-first source-release preparation with metadata/inventory/gate validation and explicit owner-dispatched publication of new tags and verified assets. See [operator sequence and recovery limits](docs/contributing/source-releases.md).
- Pin existing CI/interoperability actions to verified commits, disable persisted checkout credentials and add a weekly source dependency scan; existing runtime gates and explicit publication behavior remain.

## 0.1.1 — 2026-11-24

Security dependency maintenance release; source distribution. See [setup, upgrade, verification and limitations](docs/releases/0.1.1.md). The maintainer approved publication after final-source checks.

- Update Spring Boot 4.0.10, Jackson 2/3 managed versions and embedded Tomcat 11.0.29.
- Update Angular 21 framework/compiler to 21.2.26 and refresh compatible build dependencies.
- Patch the remaining glob/minimatch/uuid development dependencies through scoped overrides, with five actual-consumer compatibility checks.
- Record the maintenance risk review and clarify that Seal v1 header key IDs are unauthenticated metadata; no encryption format or custody change.
- Add a separate read-only dependency inventory/vulnerability-check workflow with source-linked CycloneDX Java/Web inventories, validated graph coverage and a pinned OSV scanner. See [scope, artifacts and triage](docs/security/dependency-scanning.md).

No data/schema, session, key, API or native backup-format migration is introduced. Existing architectural and deployment limitations remain. Complete final-source CI and dependency matching are required; no independent audit or vulnerability-free claim.

## 0.1.0 — 2026-11-23

First source-based MVP release. Includes the libraries and Manager described under the historical `0.1.0-rc.1` checkpoint, plus the changes below. See [release notes, setup and limitations](docs/releases/0.1.0.md).

- Select default or custom account password rules shared by generation, checking, new Vault items and rotation. The V6 migration retains default rules for existing accounts and keeps saved secrets readable. See [account password policy](docs/api/account-password-policy.md).
- Apply ambiguity, blocked-string and repeated-character rules to browser generation, including transformed keywords.
- Clarify account validation and API failures, display dismissible viewport error notifications, explain policy restrictions, and show a live reveal countdown.
- Reduce login-form heuristics on the sample checker. Edge password-manager behavior and the other affected human checks remain pending in [release evidence](docs/archive/mvp-release-evidence.md#november-20-policy-and-ux-fix-checkpoint).

- Introduce the public homepage with collapsed generator/checker tools, shared sign-in dialog, guarded account workspace, metadata overview and bounded Vault search/browsing.
- Add localized calendar-based expiry entry and a Show/Hide control to the public checker.

### Native backup and restore

- Export all or selected Vault items as a passphrase-protected `.keynest` file and restore through an authenticated review/apply workflow.
- Review duplicates before restoring: identical entries default to Ignore; changed matches offer Update existing, Ignore or Keep both. Ambiguous matches require an explicit receiving target, and updates require replacement acknowledgment.
- Native files restore items, not accounts or an entire installation. Full recovery still requires PostgreSQL backups and the separately retained matching vault key.

### November 23 verification and release decision

The maintainer reported **PASS** for **Update existing**, **Keep both** and **ambiguous-target selection**, supplementing the Chrome/Ubuntu rehearsal at `2026-11-23T18:51:17.463945-03:00` on `fda972f070af68e6d957f3c0d88e29181d23307b`. Browser/runtime/accessibility, AI-disabled operation and separate-database retained-key recovery also passed as recorded in [release evidence](docs/archive/mvp-release-evidence.md#november-23-maintainer-verification--native-restore-and-core-release-paths).

**Maintainer release decision: GO**, confirmed in chat on November 23, 2026, for the verified scope and documented limitations. The `0.1.0` source release preserves the historical `0.1.0-rc.1` checkpoint. Final source/tag and CI provenance are recorded in the GitHub Release.

Windows/Edge, a separate browser-file cross-instance round trip and a lost response after server commit are not claimed by this rehearsal. Third-party migration and public hosting remain deferred; BYOK remains disabled for core verification. Final release artifacts retain exact-SHA CI and version/provenance requirements.

## 0.1.0-rc.1

First Keynest MVP release candidate. Build Manager and the Java libraries from source.

### Libraries

- Embed password generation, policy validation, and encrypted envelopes through the standalone Java libraries. The [external consumer example](./examples/external-consumer/README.md) builds independently of Manager on Java 21 and 25.

### Manager

- Create, list, reveal, edit, and delete vault items. Manager Web automatically conceals revealed passwords. Vault cards show the time remaining to expiry and place secondary actions in a menu.
- Generate passwords in the browser with optional length, character-type, and keyword settings. The policy checker shows which rules the sample meets as you type.
- Rotate a saved password with the Vault policy or custom generation settings bounded by that policy. Show, hide, or copy a replacement before confirming the save.
- The optional BYOK workflow opens key setup in Account settings and displays the explanation on the built-in policy page. AI is disabled by default. See [BYOK policy explanations](docs/api/policy-explanations.md) for configuration, data handling, and verification status.
- Local reminder rehearsals can simulate delivery without an email provider. External reminder email remains unavailable.

### Deployment and upgrades

- Packaged local setup uses PostgreSQL and a separately started Manager Web. Follow the [Compose guide](docs/operators/local-setup.md) for prerequisites and local configuration.
- Flyway manages schema changes. Back up the database and retain the matching vault key before upgrading. See [database migrations](docs/operators/database-migrations.md) and [operations](docs/operators/runtime.md).
- Release verification and outstanding gates are tracked in the [MVP checklist](docs/archive/mvp-release-evidence.md).
