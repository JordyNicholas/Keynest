# Availability controls and saturation recovery

Roadmap M1 H6 / #313. **[verified]** These controls already exist in Manager API. This document records their availability trade-offs and a reference edge configuration; it introduces no runtime limit or shared service. T01 in the [threat model](../threat-model.md) remains Medium/open; ADR-0033 accepted the application part of T09 and T13 and asks the edge to bound floods (below). Exact-source test results belong on the issue/PR, separately from the source map below.

## Admission, rejection and recovery

| Boundary | Existing control and refusal | Recovery and remaining denial risk |
| --- | --- | --- |
| Shared password work | `PasswordHashingService` keeps one nonqueued budget per API process (#395). Each operation states its kind: **signed-in** work (password change, session revocation, owner verification requests and proofs, export and restore re-authentication) may use every slot but at most two per owner at a time; **anonymous** work (login, signup activation, first-owner setup, public password tools) may use only `max-concurrent − reserved-authenticated` slots and at most `unauthenticated-per-client` per client bucket (IPv6 by /64); the one-time startup hash is bounded only by the total. Work reaching a full budget or cap receives generic 503. | Slots release when work exits, including provider failure. When `max-concurrent` is at least 2 and `reserved-authenticated` at least 1 (the defaults), anonymous floods cannot take the reserved slot, so signed-in owners keep at least one slot; several owners or accounts can still compete for it, and there is no fairness or completion-time guarantee. The `unknown-peer` fallback bucket is bounded only by the anonymous total. Behind a reverse proxy without trusted proxies, every client shares one bucket, so set trusted proxies or `unauthenticated-per-client=0`. A disconnected caller does not prove that native work stopped. |
| Client/route windows | `RateLimitFilter` asks `RateLimitWindows`, which keeps one fixed window per keyed digest of the canonical application-relative route and the resolved client bucket (IPv6 by /64) in the shared `rate_limit_windows` table (ADR-0027 §2). One insert-or-update returns the new count, so every API instance shares the budget and a restart keeps it. Existing unexpired windows retain their count. The table holds at most `max-entries` rows per installation, judged by a row count refreshed every 10 seconds; when full, expired windows are pruned (at most once a second) and a new key that still cannot fit gets 429, as does an over-budget existing key. `Retry-After` is the configured full window length, not an exact capacity forecast. If the database cannot answer, or the limiter's own pool (4 connections, 500 ms wait, 2-second statements) is busy, the route gets 503 with `Retry-After: 1`, never an unlimited request. | Windows end at database time and are removed by a cleanup job each minute on one instance, or by pruning when the table is full. No unexpired window is evicted to admit another client. Filling the table can deny legitimate new clients across the selected routes even when their own request count is low, and the table can pass its bound by the new keys of one 10-second interval. Expiry does not guarantee admission while competing traffic continues. A database outage refuses every limited route until it answers. |
| Login identifiers | `LoginAttemptLimiter` permits one in-flight attempt per (identifier, client bucket) in each process and keeps the pair and identity budgets and known-client markers in the shared `login_budgets` and `login_known_clients` tables (`LoginBudgets`, ADR-0027 §3), holding each admitted attempt until its verdict so instances together cannot exceed the limit; verified failures reaching the limit apply a cooldown. A full table/in-flight conflict returns generic 429 with `Retry-After: 1`; cooldown reports rounded remaining seconds; an unreachable database or busy limiter pool returns 503 with `Retry-After: 1`. | Windows and cooldowns end at database time; successful sign-in resets its pair; infrastructure failure releases the attempt without adding a credential failure. Pruning runs at most once a second and a cleanup job each minute on one instance; a budget in cooldown is never removed. An attacker can cause targeted cooldown or deny other sign-ins through table pressure/stalled work. See [full accounting and recovery semantics](login-throttling.md). |

These are decisions at particular boundaries, not universal HTTP status guarantees. Selected POST routes first pass client/route limiting; login also needs identifier admission before hashing. Input bounds, CORS, authentication and other endpoint-specific permits can reject before password work is attempted. Public/optional/authenticated route classification remains governed by the [central authentication boundary](api-authentication.md); authentication does not reserve hashing capacity. Password change releases the current-proof slot before acquiring one for the new hash, so either acquisition can fail before the mutation.

The selected client-limited POST routes are catalogued in `ApiPaths.RATE_LIMITED_POSTS`; this is not a limit on every request or every expensive operation. Export/restore also have their own process-local admission/body controls; consult ADRs [0013](../../architecture/decisions/ADR-0013-authenticated-vault-export.md), [0015](../../architecture/decisions/ADR-0015-authenticated-native-restore.md) and [0016](../../architecture/decisions/ADR-0016-restore-conflict-resolution.md) for their exact scope. Owner-wide revocation and password change have separate permits/orderings in ADRs [0017](../../architecture/decisions/ADR-0017-owner-wide-session-revocation.md) and [0018](../../architecture/decisions/ADR-0018-account-password-change.md). Browser aborts and transaction timeouts are not hard deadlines for all server/native work.

## Configuration and deployment boundaries

Shipped application defaults are four shared password-work slots (one reserved for signed-in work, one anonymous slot per client), 30 requests per client/selected route per 60-second window, and 10000 client/route windows. The corresponding application settings are `keynest.password-hashing.max-concurrent`, `reserved-authenticated` (capped at `max-concurrent − 1`, so at least one anonymous slot remains), `unauthenticated-per-client` (0 disables the per-client cap) and `keynest.rate-limit.limit`, `window-seconds`, `max-entries`. Environment bindings are `KEYNEST_PASSWORD_HASHING_MAX_CONCURRENT`, `KEYNEST_PASSWORD_HASHING_RESERVED_AUTHENTICATED`, `KEYNEST_PASSWORD_HASHING_UNAUTHENTICATED_PER_CLIENT`, `KEYNEST_RATE_LIMIT_LIMIT`, `KEYNEST_RATE_LIMIT_WINDOW_SECONDS`, `KEYNEST_RATE_LIMIT_MAX_ENTRIES`. The six independent login settings and validated ranges are listed in [account throttling](login-throttling.md#configuration-and-bounds).

Both Compose files explicitly forward the three password-work and six login settings. The hosted file also forwards `KEYNEST_RATE_LIMIT_TRUSTED_PROXIES`; the local file does not. Arbitrary host environment variables are not automatically passed into containers: inspect the actual Compose environment when applying other overrides. Keep client limiting enabled. Disabling it does not disable identifier admission or the shared hashing budget, and does reopen client-level abuse paths.

Client/route windows, login-identifier budgets and known clients, and reviewed restore plans are shared through the database by every instance and survive a restart. Password-work slots and the per-process in-flight sign-in limits are still per process: restarts discard them, and adding replicas increases aggregate admitted work/attempts. Sticky routing does not turn those controls into a shared budget. More than one API instance is supported with the keyring off ([running more than one instance](../../operators/multi-instance.md)).

Before exposing an installation:

1. Restrict direct API reachability to the intended ingress. Trust only known direct proxy addresses/CIDRs, strip or replace untrusted forwarding headers at that ingress, and verify the resolved-client behavior through the actual chain. A shared proxy seen as one client can throttle unrelated users; overbroad trust can let attackers manufacture identities and fill the table. See [proxy identity guidance](../../operators/web-deployment.md#reverse-proxies-and-rate-limit-identity).
2. Configure ingress body-size, header/body-read, idle, upstream and total-request deadlines for the actual upload/workflows. Body-size bounds do not stop slow reads, and increasing proxy timeouts does not add server cancellation. Preserve the application's error, cache-control and `Retry-After` headers. Verify ordinary and rejected requests through the deployed ingress.
3. Apply shared edge admission and connection/traffic limits appropriate to the topology, including a deliberate account-abuse policy for replicas. Avoid reflecting account existence or recording raw identifiers/credentials in edge diagnostics. These deployment controls complement the local budgets; no particular cloud service is required.
4. Tune against disposable, representative workload measurements within CPU, native/heap memory, database and connection budgets. More slots consume more concurrent hashing resources; larger tables consume more memory; longer windows/cooldowns can prolong denial. Raising limits or restarting during an incident can amplify work/reset guessing budgets. This repository supplies no production throughput or DoS-immunity claim.

For a 429, respect `Retry-After` and reassess after expiry; repeated requests are not a bypass. For password-work 503, allow current work to finish and reassess capacity; there is no slot-specific retry timer. Do not automatically replay an uncertain export/restore/account mutation: use the endpoint's documented refresh/sign-in/review recovery instead. Rate/slot rejection and liveness/readiness are different signals. The [health probes](../../operators/runtime.md) do not expose slot/table saturation and can remain UP while a protected operation is refused. Collect only bounded, payload-free outcome evidence; this document adds no identifier, password, hash, token, body or key telemetry.

## Reference edge rate limits (ADR-0033 §5, T09 and T13)

The application limits above are per client and share one table; they cannot stop a flood from many addresses, which can still fill the window table (T09) or keep the anonymous password-hashing slots busy (T13). ADR-0033 accepts that for the application and asks the edge to be the outer bound. These two configurations are a starting point. The nginx one was tried on January 1, 2027 with nginx stable on one disposable installation with a private certificate: the [ingress checker](../../operators/https-ingress.md), cookie sign-in, adding and revealing an item and a 9 MB upload passed, and the 11th quick password check got `429`. The Caddy one is not tried, because its rate limiter is a third-party module; Caddy without it is in the [portable proxy](web-csp.md#portable-proxy). Neither has faced the public internet: tune the rates to your traffic and check them through your real ingress. They limit by the address the edge sees, so put them on the proxy that faces the internet, and keep `KEYNEST_RATE_LIMIT_TRUSTED_PROXIES` set to that proxy only ([proxy identity](../../operators/web-deployment.md#reverse-proxies-and-rate-limit-identity)).

The rates are about the API's own: 30 requests a minute per address, with a short burst, shared across the routes where an anonymous caller can start password work (sign-in and its second step, sign-up and activation, first-owner setup, the browser session's sign-in and unlock, and the public password tools), and a looser limit on the rest of the API, which includes the browser session bootstrap that Manager Web calls on every page load. The API counts each route separately and groups IPv6 addresses by /64; these examples count per address. A refusal at the edge is a `429` without the API's `Retry-After`; Manager Web reads only the status, so it treats it the same way. The body limit allows the largest restore file, 8 MiB of encrypted data encoded in a JSON request ([ADR-0015](../../architecture/decisions/ADR-0015-authenticated-native-restore.md)).

**nginx** (`ngx_http_limit_req_module` and `ngx_http_limit_conn_module`, both built in):

```nginx
# In the http block.
limit_req_zone  $binary_remote_addr zone=keynest_password:10m rate=30r/m;
limit_req_zone  $binary_remote_addr zone=keynest_api:10m rate=10r/s;
limit_conn_zone $binary_remote_addr zone=keynest_conn:10m;
limit_req_status  429;
limit_conn_status 429;

upstream keynest_api {
  server 127.0.0.1:8080;
}

server {
  # ... TLS and the headers from the HTTPS ingress guide ...
  # nginx sends no client address by default. Without this, the API sees every request as the proxy's and puts
  # everyone in one bucket once KEYNEST_RATE_LIMIT_TRUSTED_PROXIES names the proxy.
  proxy_set_header Host              $host;
  proxy_set_header X-Forwarded-For   $remote_addr;
  proxy_set_header X-Forwarded-Proto $scheme;
  client_max_body_size 12m;
  client_header_timeout 10s;
  client_body_timeout 10s;
  limit_conn keynest_conn 20;

  # The routes where an anonymous caller can start password work.
  location ~ ^/api/v1/(auth/(login|register|bootstrap|registrations/)|browser/(login|unlock)|tools/(validate|hash-password|verify-password)) {
    limit_req zone=keynest_password burst=10 nodelay;
    proxy_pass http://keynest_api;
  }

  location /api/ {
    limit_req zone=keynest_api burst=40 nodelay;
    proxy_pass http://keynest_api;
  }
}
```

**Caddy** has no rate limiter of its own. The `rate_limit` directive below comes from the third-party `caddy-ratelimit` module, which you build into Caddy with `xcaddy build --with github.com/mholt/caddy-ratelimit`; review that module like any dependency before you use it. Without it, limit at another layer, such as your host's firewall or the CDN in front.

```caddyfile
{
  order rate_limit before reverse_proxy
}

keynest.example.com {
  request_body {
    max_size 12MB
  }

  @password path_regexp ^/api/v1/(auth/(login|register|bootstrap|registrations/)|browser/(login|unlock)|tools/(validate|hash-password|verify-password))
  rate_limit @password {
    zone keynest_password {
      key    {remote_host}
      events 30
      window 1m
    }
  }

  rate_limit /api/* {
    zone keynest_api {
      key    {remote_host}
      events 600
      window 1m
    }
  }

  # Caddy 2 sends X-Forwarded-For itself. Manager Web's own files are served as your setup has them.
  reverse_proxy /api/* 127.0.0.1:8080
}
```

A per-address limit still lets many addresses through, so keep a CDN or provider flood protection in front of a public installation, and keep the database and the API's own limits as they are. With more than one API instance, edge limits are counted per edge node unless your edge shares them.

## One-at-a-time guards with more than one instance (ADR-0027 §5)

Each guard below is a non-queued slot in one API process. ADR-0027 §5 asks, for every guard, whether it also keeps one owner's data consistent; where it does, that consistency must come from the database. The audit for step 5 (December 15) found that every guard that protects an owner's data already does its final checks and writes in one transaction that locks the owner's `users` row (`SELECT ... FOR UPDATE`, or JPA `PESSIMISTIC_WRITE`) and re-reads the state it depends on. So each guard is only a resource cap: with several instances, the total admitted work is the number of instances times the cap, and no owner's data depends on two requests reaching the same process. No code changed in that step.

| Guard (per process) | What it caps | What keeps the owner's data consistent | Test with two independent guards on one database |
| --- | --- | --- | --- |
| `PasswordChangeService` slot (1) and the browser path through `BrowserSessionTransactions` | Concurrent password replacements and their Argon2 work | `PasswordChangeTransactions.replace` and `BrowserSessionTransactions` lock the owner row and replace the hash only if it still equals the hash verified before the lock, then delete and reissue sessions | `PostgresPasswordChangeIntegrationTest.independentPasswordChangesCannotBothCommitFromTheSameOldAuthority`; `BrowserPasswordReplacementContract.independentlyAdmittedCompetingChangesCannotBothCommit` and `competingRevocationAndChangeCannotBothUseOldAuthority` (H2 and PostgreSQL) |
| `SessionRevocationService` slot (1) | Concurrent revoke-all requests and their Argon2 work | `SessionRevocationTransactions` locks the owner row and requires the verified hash and the acting session to still be current before deleting sessions | `PostgresSessionRevocationIntegrationTest.racingIndependentWorkersCanConsumeTheActingAuthorityOnlyOnce` and `loginAndRevocationBothWaitForTheSameParentAccountLock` |
| `AccountVerificationService` password slot (1) | Activation, owner confirmation and verified password replacement, with their Argon2 work | `VerificationStore` and `AccountVerificationTransactions` consume the single-use proof in the database, locking the owner row first where the proof names an existing owner | `AccountVerificationContract.twoApplicationReplicasCannotActivateTheSameProofTwice` and `typedConfirmationIsSingleUseAcrossConcurrentTransactions`; `BrowserOwnerVerificationContract.independentConfirmationsHaveOneSuccessAndOneReplayRefusal` |
| `VaultRestoreRequest` and `VaultExportAdmission` slots (1 each), shared by restore | Memory for one restore body and one bulk operation | `VaultRestoreService` locks the receiving owner row, recomputes the receiving state and refuses with `RESTORE_CHANGED` when it differs from the reviewed snapshot; the single-use plan is in the database (ADR-0027 §4) | `PostgresPortableRestoreIntegrationTest.independentInstancesSerializeRestoreAndRejectTheLosingStaleReview`; `RestorePlansContract` (H2 and PostgreSQL) |
| `VaultExportAdmission` slot for export, `EncryptedVaultBackup` slot | Memory and key-derivation work for one export or backup file | Not needed: export reads the vault and writes nothing | None needed |
| `AiAdmission` (2 at a time, 20 a minute, 5 a minute per user) | Calls to the AI provider | Not needed: it writes nothing | None needed; with several instances each limit applies per instance |
| `PasswordHashingService` slots and the in-flight sign-in limits | Argon2 CPU and memory | Not needed: they protect capacity, not data; sign-in budgets are shared (ADR-0027 §3) | Covered in the source map below |

Because each cap is per process, keep edge admission as the outer bound when running more than one instance.

## Source and negative-test map

Paths below are relative to `apps/manager-api/src/`.

| Boundary | Implementation | Existing tests and their scope |
| --- | --- | --- |
| Shared hashing | `main/java/dev/keynest/manager/security/PasswordHashingService.java` | `test/java/dev/keynest/manager/security/PasswordHashingServiceTest.java`: shared hash/verify saturation, provider-failure release and owned-buffer clearing; `test/java/dev/keynest/manager/auth/AuthServiceLoginTest.java`: known/unknown capacity refusal and recovery. |
| Client/route table | `main/java/dev/keynest/manager/api/RateLimitFilter.java`, `main/java/dev/keynest/manager/limits/` (`RateLimitWindows`, `LimiterPool`, `RateLimitMaintenance`), `main/resources/db/migration/V20__rate_limit_windows.sql`, `main/java/dev/keynest/manager/http/ApiPaths.java`; configuration under `main/java/dev/keynest/manager/config/RateLimitProperties.java` | `test/java/dev/keynest/manager/api/RateLimitFilterCapacityTest.java`: full active table refuses a new client with 429/Retry-After, different peers and route budgets, and an unavailable store gives 503. `test/java/dev/keynest/manager/limits/RateLimitWindowsContract.java` (on H2 and, with Docker, PostgreSQL): window expiry and restart, count capping, IPv6 /64, two instances sharing a window and admitting exactly the limit under concurrency, full table without eviction, prune spacing, busy pool and blocked statement refusal, cleanup of expired windows only, and no client or route stored. `LimiterPoolTest`: first requests to an unreachable database are refused without queueing. |
| Identifier admission | `main/java/dev/keynest/manager/auth/LoginAttemptLimiter.java`, `main/java/dev/keynest/manager/limits/` (`LoginBudgets`, `LoginBudgetMaintenance`), `main/resources/db/migration/V21__login_budgets.sql` | `test/java/dev/keynest/manager/auth/LoginAttemptLimiterTest.java`: cooldown/expiry, full-table reclaim, late failures still counted, concurrent/idempotent reservations, error release and 503 when the database is unreachable. `test/java/dev/keynest/manager/limits/LoginBudgetsContract.java` (on H2 and, with Docker, PostgreSQL): two instances admitting exactly the failure limit under concurrency, sharing cooldowns and known clients, a per-installation bound, cleanup that keeps cooldowns, and no identifier or address stored. `LoginThrottleHttpIntegrationTest.java` and `LoginThrottleFailureTest.java` in that directory cover HTTP multi-client and service-failure behavior. |

These negative tests exercise bounded cases, not sustained production overload, fairness, ingress deadlines or distributed enforcement. Retain all seven CI checks (Java 21/25, external consumer 21/25, Angular, packaged and hosted Compose) and the dependency workflow on the exact candidate SHA. Record their actual results in #313/the PR; a test filename, configuration or a previous release walkthrough is not evidence that this candidate ran. Operator topology/load validation and formal acceptance of remaining risk are separate decisions. Documentation rollback removes the guidance/links only; it changes no runtime admission, data, key or session contract and must not be described as removing the implemented controls.
