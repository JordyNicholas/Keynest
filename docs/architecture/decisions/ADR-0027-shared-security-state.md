# ADR 0027 — Shared security state and running more than one API instance

## Status

**Accepted** — December 14, 2026 (America/Sao_Paulo), #520, owner decision D23 ([roadmap §7](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions)). Proposed the same day. Acceptance fixes the design below; it is not evidence of implementation. Implementation goes through focused major PRs (M-b) in the build order of part 9, each carrying the evidence listed below, and each needs the owner's yes before it merges (D17).

**Owner decision, December 14, 2026 (D23).** Asked whether to accept this ADR with the maintainer's four suggestions, the owner answered: "Accept ADR-0027". So:
1. Several instances are supported with the keyring off; with the keyring on, an installation stays at one instance and a second one refuses to start. Shared key custody is a later design.
2. Durable security events record the owner's account ID for signed-in requests, never an email or client address, and nothing for failed sign-ins. *Amended with the passkey fixes of December 31, 2026 (ADR-0034, "Later fixes"), which merge only on the owner's yes: a finished sign-in records the account it signed in too, so that the owner's Recent activity lists it.*
3. Security events are kept 90 days by default, configurable.
4. PostgreSQL is the only implementation; the in-memory limiter and plans are removed once replaced.

**Amended by [ADR-0043](ADR-0043-keynest-run.md) §6 (owner decision D43, December 31, 2026).** Making, revoking and using a run token writes its event in the same transaction, so those three can't be dropped: without the row the step doesn't happen. Every other event stays queued as part 7 says.

**Amended by [ADR-0044](ADR-0044-read-only-agent-tools.md) (owner decision D44, December 31, 2026), once its step 1 is built.** Agent routes get a limit per purpose with their own keys, and security events gain two fields, for the agent connection and the tool, and name the owner on the agent events that ADR-0044 §7 lists.

**Amended by [ADR-0047](ADR-0047-agent-access-you-approve.md) (owner decision D48, January 2, 2027), once it is built.** Starting a helper, allowing a task, letting an agent ask, approving a run and releasing a login write their events in the same transaction, so those can't be dropped. Security events gain one field, the run's ID. The first three are built; the last two and the field aren't yet.

This is the M2 Track A item "shared limiter and audit storage, with operation on more than one API instance" ([roadmap §4A](../../contributing/project/roadmap.md#4a-post-release-operating-model-and-milestones)). D20 moved it from M1 to M2 on December 11, 2026. It answers review finding E3 ([December 2 review](../../design/2026-12-02-source-product-market-review.md)), which recommends PostgreSQL first and moving the limiter and the audit together, and ADR-0025 part 5, which says the anchor needs a store that serializes writers across instances before several instances are supported.

## Context

The API keeps several pieces of security state in process memory. On one instance this works, but each restart resets it, and a second instance would multiply or split it:

| State | Where it is today | Threat-model row | Effect of a restart | Effect of two instances |
| --- | --- | --- | --- | --- |
| Rate limits on selected POST routes (`RateLimitFilter`): fixed windows per (client, route), bounded table that fails closed when full | Process memory | T09 | Every window resets | Each instance allows the full limit |
| Sign-in budgets (`LoginAttemptLimiter`): failures per (identity, client) and per identity, cooldown, known clients | Process memory, keyed with an HMAC key that is random per process | T01 | Budgets and known clients reset | Each instance allows the full budget; a known client on one instance is unknown on the other |
| Password-hashing admission (`PasswordHashingService`): Argon2 slots, the slot reserved for signed-in work, two slots per owner | Process memory | T13 | No lasting effect | Total work is the number of instances times the slots |
| Restore plans (`VaultRestorePlans`): single-use tickets, 5 minutes, at most 64 | Process memory | T19 | Plans are lost; the owner reviews again | A plan made on one instance cannot be applied on the other |
| One-at-a-time guards: export, backup file, restore, account verification, password change, session revocation; AI requests allow two at a time plus a limit per user | `Semaphore` per process | T13 | No lasting effect | Each instance has its own guards, not one per installation |
| Security events (`SecurityEventLogger`) | Log lines only | None | Kept only by the log backend | Split across instance logs |
| Scheduled jobs (nine `@Scheduled` methods and the verification delivery schedule) | Every instance runs every job | None | None | Cleanup and migration batches run on every instance |
| First-owner setup token (ADR-0023) | One token window per process | None | A new token | Each instance prints its own token |
| Keyring and rollback anchor (ADR-0026, ADR-0025) | The Keynest state directory, locked to one process | T05, T06 | Kept | Two copies of the state directory drift apart (below) |

Some state is already shared through PostgreSQL: sessions, browser CSRF state with its gate row, verification state with its gate, the first-owner claim, per-user data keys and the expiry notification outbox, which already claims rows with a lease.

**The keyring and the anchor are the hard part.** The state directory lock (`state.lock`) stops two processes from using one directory. It does not stop two instances that each have their own copy of the directory, for example two containers with copied volumes, from running against one database. Each instance's anchor logs would miss the other's writes and report them as rollbacks, and a rotation on one instance would fork the keyring. The anchor cannot move into the database, because its purpose is to detect a rolled-back database (ADR-0025, "Anchor kept in the database").

## Decision

### 1. PostgreSQL is the shared store

- Shared security state moves to PostgreSQL. Every installation already has it, and V11 already keeps CSRF and quota state there.
- It applies to every installation, one instance or several. A restart no longer resets sign-in budgets, rate limits or restore plans.
- There is one implementation. The in-memory limiter and plans are removed once their replacements merge, so that tests and production run the same code (D23 answer 4).
- The new tables take time from the database (`clock_timestamp()`, which unlike `now()` moves on inside a transaction), so that instance clocks cannot disagree about windows. The limiter's statements commit on their own, so they use `CURRENT_TIMESTAMP`, which is statement time there, as the leases of part 6 do. The existing shared tables (browser CSRF state, reminder claims) keep using the instance clock, so the operator page asks for synchronized clocks (NTP) on every instance.
- Limiter writes use a small dedicated connection pool with a short statement timeout. A flood of unauthenticated requests then exhausts that pool, not the one that signed-in vault requests use.
- When the database cannot be reached, or the limiter pool is busy, limited routes refuse with `503`, never letting requests through unlimited. Sign-in already needs the database.

### 2. Rate limits (T09)

- A new table holds one row per key with its window start and count. The key is a keyed digest of the route and the client bucket, never the address itself.
- **One change:** today the key is the raw resolved address. It becomes the client bucket that sign-in already uses (`ClientBucket`), which groups an IPv6 address by its /64, so one IPv6 client cannot spread its requests over many addresses.
- A limited request counts itself with one insert-or-update and reads the new count in the same statement, so two instances cannot both see room for the last request. As today, a window starts at a key's first request and a new one starts once it has expired.
- The limit and the window length stay as today (`keynest.rate-limit.*`).
- The table stays bounded: `keynest.rate-limit.max-entries` becomes a limit per installation. A row count, refreshed every 10 seconds on each instance, decides whether the table is full. When it is, expired windows are removed first; if it is still full, a new key is refused with `429`, as today. No unexpired window is evicted. Because the count is refreshed, not exact, the table can pass the bound by the new keys that arrive in one 10-second interval.
- A cleanup job (part 6) removes expired windows.

### 3. Sign-in budgets and known clients (T01)

- New tables hold the pair budgets (identity and client), the identity budgets with their cooldown, and the known clients with their expiry. Rows hold keyed digests, counts and times, never an email address or a client address.
- Failure limits, windows, the cooldown, the known-client lifetime and the bounds stay as today (`keynest.login-throttle.*`); the bounds become per installation.
- **An attempt is counted when it is admitted,** in the same statement that checks the budget, and refunded when the password matches. Today a failure is counted only after the password check, which is safe in one process because sign-ins in flight are limited per process. Across instances that would let each instance's attempts in flight pass the budget.
- The limit of two sign-ins in flight per identity stays per process. With admission counted up front, it only bounds concurrent password work, so its total is two per instance (documented).

**The limits key.** The keyed digests of parts 2 and 3 need a key that every instance shares and that a database reader does not have, because client buckets and email addresses are easy to guess one by one. It is derived with HKDF-SHA-256 under its own label: from the active master key with the keyring on, and from the environment vault key with the keyring off. Nothing new is stored, so the keyring file, its backup and the rotation drill do not change. A master key rotation changes the limits key, which resets every budget and known client once. That is acceptable: the worst case is one cooldown for a known network.

### 4. Restore plans (T19)

- A new table holds each plan under the SHA-256 of its ticket, as the map does today, with its expiry.
- The plan itself (binding digests, file snapshot digest, counts and reviewed decisions) is sealed with AES-256-GCM under a key derived with HKDF-SHA-256 from the ticket (label `keynest restore plan v1`). The row ID and the expiry are bound into the associated data. A database reader sees only ciphertext and cannot change a plan or its expiry; the server opens a plan only when a request presents the ticket.
- Applying a plan deletes its row and returns it in one statement whose condition includes the owner and the binding digest, so a ticket works once across all instances. As today, a request with another binding leaves the plan in place.
- The limit of 64 open plans and the 5-minute expiry stay, per installation.
- Implementation note (step 4): H2 has no `DELETE ... RETURNING`, so applying reads the row and then deletes it with the same condition. Rows never change after they are written, so only the request whose delete removes the row gets the plan, which keeps the single-use guarantee across instances. Issuers and the cleanup job take a one-row guard first, so the count of open plans is exact.

### 5. One-at-a-time guards and Argon2 admission (T13)

- **Resource caps stay per process.** Argon2 slots, AI admission, and the export, backup and restore slots limit CPU and memory on one host. With several instances their total is the number of instances times the cap. The operator page says so, and edge rate limiting stays the recommended outer bound ([availability controls](../../security/controls/availability.md)).
- **Correctness moves to the database.** Where a guard also keeps one owner's data consistent (password change, account verification, session revocation and restore), the implementation takes a row lock on that owner's account row in the same transaction. Each guard is checked: if the database already serializes it, it is documented as a resource cap only.
- Implementation note (step 5, December 15): the audit found that password change, session revocation, account verification and restore already lock the owner row and re-check their state in the transaction that writes, with tests that race two independent guards on one database. Every guard is therefore documented as a resource cap only, in [availability controls](../../security/controls/availability.md#one-at-a-time-guards-with-more-than-one-instance-adr-0027-5); no code changed.

### 6. Scheduled jobs

- A new `job_leases` table holds one row per job: the holder instance and when the lease ends. A run claims the lease with one conditional update, so one instance runs it.
- Each process start gets a random holder ID. A run renews its lease while it works and releases it at the end. A lease that is not renewed ends after twice the job's interval, and never sooner than 5 minutes, so a stopped instance never blocks a job for long and a slow batch does not overlap the next.
- A job whose lease was lost may run again on another instance, so every leased job must be safe to repeat. The implementation checks each one.
- **Installation-wide jobs take a lease:** session cleanup, verification maintenance, browser CSRF maintenance, the expiry outbox scan, reminder dispatch, the Seal migration batches, the data key reseal, and the cleanup and retention jobs of parts 2, 3, 4 and 7.
- **Instance jobs keep running on their own:** data key cache maintenance, scheduled master key rotation and anchor compaction, which belong to the state directory (part 8). The verification delivery schedule takes no lease either: it claims each delivery row before sending, so two instances never send the same message.
- Lease statements commit on their own, never inside a caller's transaction (the code refuses that), so they use `CURRENT_TIMESTAMP`, which is statement time there on PostgreSQL and also works on H2, in place of `clock_timestamp()`.

### 7. Durable security events

- Every security event is also written to a new `security_events` table, with the same fixed fields as the log line: schema version, event ID, time, action, outcome and HTTP status. The anchor events' extra fields are kept too, validated against a fixed list: `item_id` and `mismatch` for VAULT_ANCHOR_MISMATCH, and the counts of VAULT_ANCHOR_REANCHOR and VAULT_ANCHOR_COMPACTION. KEYRING_ROTATION_SCHEDULED has no extra field.
- **Who acted.** For a signed-in request, the row records the owner's account ID (D23 answer 2). So does a finished sign-in (amended, see Status). A failed sign-in records none, because recording it would show which accounts exist. A row never records an email address, a client address, a path, a header, a label or a secret.
- **The log stays authoritative for rollbacks.** A restored or rolled-back database loses the events written after its backup, including anchor mismatch events, so the log line remains the copy to keep for those.
- **Never in the way of a request.** Events go through a bounded in-process queue and are written in batches after the response. When the queue is full or the database fails, the event is dropped and counted, and a warning is logged at most once a minute. The log line is still written, as today.
- **Retention.** `keynest.security-events.retention` (default 90 days, D23 answer 3). A daily job with a lease deletes older rows. When an account is deleted, its events stay with the account ID removed.
- **Not claimed.** These rows are not proof that a change committed, and they are not a complete attack history: an event may be dropped, and an operator with database access can change them. They are the durable record that M3's agent leases need, not tamper-evident audit.
- **Not in this ADR.** A screen where owners see their own events, and an administrator view, come later with the administrator features.
- Implementation note (step 6, December 15): the account ID is the owner that central authentication resolved for the request, or, on the browser session, sign-out and password routes that central authentication never sees, the owner of the cookie session once it and its CSRF check pass. A sign-in that issued its session records the account it signed in (since the December 31 amendment). So a refused sign-in, a password step that still needs a code, a registration, first-owner setup, a public route and a request refused before authentication record none; the account appears on its next request. Each instance writes its queue on its own thread about once a second, in batches of 500 in one transaction; a failed batch drops it and everything queued behind it, counted, so a database outage costs one wait. A clean stop writes what is left unless the writer is still busy after 10 seconds. `account_id` has no foreign key: on PostgreSQL its check would take a share lock on the owner's row and wait behind password changes and restores, linking accounts' availability. Instead the insert reads the account with a plain subselect, and the retention run removes the account ID of events whose account no longer exists, so "its events stay with the account ID removed" holds by the next daily run. Retention runs five minutes after each start and then daily, deleting 5,000 rows at a time until none are left, at most 10 million a run. See [security events](../../security/events.md#events-kept-in-the-database-adr-0027-part-7).

### 8. What running more than one instance means

- **Keyring off** (the environment vault key): several instances against one database are supported once parts 1 to 7 are built. Rolling updates are supported inside one schema version; the existing migration notes still say when every old writer must stop first.
- **Keyring on** (the default): one instance per installation, as today (D23 answer 1).
  - A new installation claim turns the copied-directory hazard into a clear error. An instance with the keyring on holds a claim row in the database, renewed every 15 seconds and valid for 60. A second keyring-on instance refuses to start while a valid claim exists and says why. One-off starts with a code (`docker compose run …`) take the claim too.
  - **Fencing.** Each claim taken gets a new generation number. Every vault write and keyring job checks, in its own transaction, that its instance still holds the current generation. When a renewal fails or comes later than 30 seconds, the holder stops vault writes and keyring jobs and exits. A paused or cut-off instance therefore cannot keep writing after another has taken over.
  - A deploy that stops the old instance first (`Recreate`) waits up to 60 seconds for a killed instance's claim to end. A clean stop releases it at once.
  - Binaries older than V19 ignore the claim, so a mixed fleet is not supported; the migration notes say so.
  - The data key cache, the anchor state and the once-per-process report of anchor mismatches stay per process. That is safe only because the keyring stays at one instance.
  - Several keyring-on instances need a later design for shared key custody and an anchor store that serializes writers outside the database, for example an external key service and object storage with conditional writes. D14 C put external key services "later", and ADR-0025 part 5 leaves the anchor store to this work. This ADR records that as the next step, not a decision.
- **First-owner setup** runs with one instance until the first owner exists, because each instance prints its own token. The operator page says so.
- **Switching browser sessions on or off** still stops every instance first ([browser sessions](../../operators/browser-sessions.md#switch-and-rollback-single-instance)).

### 9. Build order

One focused PR each, migrations from V18:
1. Job leases, the keyring installation claim with fencing, and the limits key (parts 3, 6 and 8).
2. Shared rate limits (part 2).
3. Shared sign-in budgets and known clients, with the limits key (part 3).
4. Shared restore plans (part 4).
5. Row locks behind the one-at-a-time guards (part 5).
6. Durable security events (part 7).
7. The operator page "Running more than one instance", the threat-model rows T01, T09, T13 and T19, and the two-instance test in CI.

Implementation note (step 7, December 15): the operator page is [running more than one instance](../../operators/multi-instance.md). T01, T09 and T19 were updated with their steps; T13 now says the slots are per instance and that more instances change capacity, not correctness. `TwoInstanceContract` starts two whole API servers on one database and reaches them over HTTP, on H2 locally and on PostgreSQL in CI, and covers evidence 1 except the late-renewal and old-generation cases, which `InstallationClaimContract` shows on the claim itself. The claim is held per process, so the keyring case starts its second instance as a separate JVM. Evidence 2 to 7 are covered by each step's own contracts (rate windows, sign-in budgets, restore plans, job leases, security events, migrations).

## Consequences

- Sign-in budgets, rate limits and restore plans survive a restart, on one instance too.
- Each limited POST request and each sign-in attempt costs one more database write. Security events cost about one more write per request, because most requests emit one (sign-in checks, vault lists), but they are batched after the response. With the keyring on, each vault write also checks the claim generation. Part 9's PRs measure the added time on CI hardware and record it.
- A database reader now sees keyed digests with counts and times, restore plan ciphertext, and security events with times, actions, outcomes and account IDs. No secret, email address or client address is added to the database.
- Restoring a database backup brings back old budgets and events. That is harmless: budgets expire, and events are records.
- The threat model changes with the last PR:
  - T01 and T09 no longer say that restarts and replicas reset or multiply the budgets and windows;
  - T13 says that Argon2 admission is per instance;
  - T19 no longer says that plans are per process.
- With the keyring on, nothing changes about the number of instances, but a copied state directory now fails at startup instead of drifting.

## Alternatives considered

- **Redis or Valkey.** Fast, with built-in expiry, but a new service for every self-hosted installation. It can be offered later as another store behind the same interfaces.
- **Sticky sessions at the load balancer.** Keeps one owner on one instance, but budgets per identity are attacked from many clients, and plans would work only by luck.
- **Dividing each limit by the number of instances.** Inaccurate with uneven traffic, and wrong as soon as the number changes.
- **Keeping the in-memory limiter as an option.** Two implementations to test and keep in step. Rejected (D23 answer 4).
- **Security events to the log only.** The current state. It has no durable record, which M3 needs before agent leases.
- **A shared state directory on a network file system.** ADR-0025 does not support it.

## Required evidence before an implementation is accepted

1. **Two instances in CI.** Two API processes against one PostgreSQL show that:
   - failures on one instance count on the other, and a known client on one is known on the other;
   - one rate-limit window is shared;
   - a plan made on one instance is applied once on the other, and a second use fails;
   - each installation-wide job runs once per interval;
   - a second keyring-on instance refuses to start, and starts once the first stops;
   - an instance whose claim renewal is held back past 30 seconds stops writing and exits, and a write with an old claim generation is refused.
2. **Restart.** Budgets, windows and plans survive a restart.
3. **Bounds and failures.** A full table fails closed for new keys and never evicts an unexpired row. A database error or a busy limiter pool refuses limited routes with `503`, and a flood of limited requests does not slow signed-in vault requests. A full event queue drops events, counts them and never changes a response. A leased job that loses its lease mid-run is safe to run again.
4. **Races.** Concurrent requests at the limit admit exactly the limit, on one instance and across two. The same holds for sign-in attempts against one identity's budget.
5. **Privacy.** Synthetic sentinels (email, client address, password, labels) never appear in the new tables, and plan rows decrypt only with their ticket.
6. **Correctness guards.** For each guard in part 5, a test with two concurrent operations for one owner shows the database serializes them.
7. **Migrations.** V18 onward apply to an existing database, and an older binary still starts against the new schema, which it ignores.
8. **Docs.** The operator page, the security events page, the configuration tables and the threat model match the code.

## Questions

**Settled.** The four questions in #520 (keyring-on instances, who acted, retention, one implementation) were answered on December 14 with the maintainer's suggestions (D23, Status). No question is open.
