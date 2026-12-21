# Runtime operations

## Manager health probes

Manager exposes status-only Actuator health checks on its application port, independent of hosting provider. All profiles inherit these defaults.

| Endpoint | Checks | Use |
| --- | --- | --- |
| `GET /actuator/health/liveness` | Spring application liveness state | Restart only when the application itself is unhealthy |
| `GET /actuator/health/readiness` | Spring readiness state and database connectivity | Remove the instance from traffic while it cannot serve database-backed operations |
| `GET /actuator/health/backup` | With the keyring on, whether a backup of the state directory was confirmed within `KEYNEST_KEYRING_BACKUP_WARNING_AFTER` (30 days) | A monitor alert: `BACKUP_DUE` with HTTP 200 asks for a backup and never affects traffic ([keyring](keyring.md#when-a-backup-is-due)) |
| `GET /actuator/health` | Aggregate configured health contributors | General operational health; prefer the explicit groups for orchestration |

Healthy probe responses are HTTP 200 with only `{"status":"UP"}`. The aggregate `/actuator/health` response also lists the public group names `backup`, `liveness` and `readiness`. The backup group answers `{"status":"BACKUP_DUE"}` with HTTP 200 while a backup is due; that status ranks below UP, so the aggregate stays UP. Like the other groups it needs no sign-in, so it tells anyone who reaches it whether the keyring is on and whether a backup is due. A database connectivity failure produces readiness HTTP 503 with only `{"status":"DOWN"}` while liveness stays UP. Readiness recovers when connectivity returns. Application shutdown/startup availability state can also make an instance unready. Flyway or key validation failure prevents successful application startup, so probes cannot report success for an instance that failed to start.

Health details and component names are hidden, including database URLs and exception text. The Actuator discovery page is disabled. Only read access to the health endpoint is enabled; environment, configuration, heap dumps, logger controls, metrics, mappings, migrations, and other diagnostic endpoints are unavailable. JMX endpoint exposure is disabled. Changing these defaults requires a review of authentication, network access, and sensitive data exposure.

Route probes through a private operator/orchestrator path where practical. The endpoints require no session token and reveal only coarse availability; restrict their public routing at the edge when external access is unnecessary. Configure probe timeouts and failure thresholds for the actual database/network latency. These checks are synchronous and depend on datasource connection timeouts; they do not provide an independent timeout or a distributed availability guarantee.

Example local check after startup:

```bash
curl --fail http://localhost:8080/actuator/health/liveness
curl --fail http://localhost:8080/actuator/health/readiness
```

The tools `/api/v1/tools/health` endpoint remains a compatibility/demo response and does not check the database. It also says whether the vault reads with the public demo key (`demoKey`) and whether the demo seal and open answer (`developmentTools`), so the [HTTPS ingress checker](https-ingress.md) can fail a real host that has either; both are `false` on a correctly configured installation. `demoKey` is `true` while any key marked as the demo key is in the keyring, whatever its state. Like the rest of the route, both fields need no sign-in, so anyone who reaches the API sees them. Use the readiness endpoint for traffic routing. See the [Compose options](local-setup.md) and verify the chosen probe routing and orchestration settings in the target environment.

`HealthEndpointIntegrationTest` exercises healthy responses, datasource failure/recovery, liveness independence, and denial of diagnostic endpoints. The outage is injected into the datasource after application startup; a PostgreSQL network-outage rehearsal remains deployment evidence to collect. See [database migrations](database-migrations.md) and the [threat model](../security/threat-model.md) for backup/restore and release checks.

## Expired-session storage hygiene

The API removes at most 500 expired sessions per five-minute scheduled tick by default. Active sessions remain valid. See [worker bounds, failure behavior and V7 upgrade](../security/controls/session-cleanup.md) before tuning the batch or delay; cleanup failure does not permit expired authentication. Owner-wide sign-out and account password change are described below.

## Owner-wide sign-out

Account settings → Sign out all devices requires fresh current-password verification and ends the current session too. It preserves Vault data and permits later valid sign-in. Review [database ordering, lost-response handling and rollback](../architecture/decisions/ADR-0017-owner-wide-session-revocation.md); revocation does not retract responses or retrospectively cancel work already authorized. Email verification, MFA and password recovery remain separate designs.

## Changing the account password

Account settings → Change password verifies the current password, replaces the hash and every prior session atomically, and issues a fresh bearer for the current browser. Vault keys/data and export passphrases stay unchanged. On an uncertain response, sign in again with the new password first; the browser does not replay the request. See [ordering, failure/rollback and retained-key recovery](../architecture/decisions/ADR-0018-account-password-change.md). Restoring an older database may restore an older password/session state; verify that state after recovery and deliberately revoke/change again when required.

## Debug logging

Manager does not start with `DEBUG` or `TRACE` on the root logger or on Keynest's, Spring Security's, Spring web's or Tomcat's loggers (`dev.keynest`, `org.springframework.security`, `org.springframework.web`, `org.springframework.http`, `org.apache.coyote`, `org.apache.tomcat`, `org.apache.catalina`; Tomcat's request reader prints raw request bytes at `DEBUG`), or with Spring's request-detail logging (`spring.mvc.log-request-details`, `spring.codec.log-request-details`), because those logs can carry passwords, tokens and keys ([ADR-0033](../architecture/decisions/ADR-0033-open-security-risks.md) §5, T11). It stops at startup and names the loggers. The check reads the levels the logging system applied, so it covers `LOGGING_LEVEL_*` variables, `logging.level.*` properties, Spring Boot's `debug` and `trace` switches and a custom Logback file alike, with or without lazy initialization.

For a debugging session, set `KEYNEST_LOGGING_ALLOW_DEBUG=true`; Manager then starts and warns once, naming the loggers. Even then, the two Spring loggers that print request and response objects (`org.springframework.web.servlet.mvc.method.annotation` and `org.springframework.web.method`) stay at `INFO` unless you set them yourself. Turn debug logging off again afterwards, and delete the logs it wrote. Any value other than `true` or `false` stops startup.

## Who may use the password tools

The password tools on Manager Web's tools page, and any other client, call API routes that take or return a password: `POST /tools/validate`, `/tools/generate`, `/tools/hash-password` and `/tools/verify-password` (and the development-only `/tools/seal` and `/tools/open`). `KEYNEST_PUBLIC_TOOLS` (`keynest.tools.public-access`) decides who may use them (ADR-0033 §5, T10):

| Value | Who | Anyone else gets |
| --- | --- | --- |
| `on` (default) | Anyone, as before | |
| `signed-in` | A signed-in owner, by bearer or by browser session | `401` |
| `off` | No one | `404` |

`GET /tools/health` and `GET /tools/policy` stay open whatever the value: they take no password and return none. Choose `signed-in` or `off` for an installation that only its owners reach and that has no use for anonymous tools: it stops the API from serving as an open password checker or hashing service. Manager Web says so on the check page when the API refuses. Generating a password happens in the browser, so the generator page keeps working. The rate limits on validate, hash-password and verify-password apply in every mode, and a refused request still counts against them. With `off`, a request with a malformed body can still get `400` or `415` before the `404`, which shows that the route exists; it does no password work. The value must be exactly `on`, `signed-in` or `off`; anything else, an empty value included, stops startup. The setting works with and without the Docker profile.

## Saturation and admission failures

Hashing slots and bounded client/route and login-identifier tables protect process resources, but can deny legitimate users when occupied/full. A 503 at password-work admission and a 429 at a limiter are distinct from probe health; readiness can remain UP. See [availability controls](../security/controls/availability.md) for admission ordering, expiry/recovery, safe tuning, restart/replica limits and shared ingress requirements. Do not automatically replay an uncertain mutation after a connection failure. This guidance does not accept the open T01/T09/T13 residual risks.

## Rate-limit configuration

For selected POST routes, the default client/route budget is 30 requests per 60 seconds. Overflow returns HTTP 429 with `Retry-After`. The windows are kept in the database (ADR-0027 part 2), so every API instance shares them and a restart does not reset them. IPv6 clients are grouped by their /64. If the database cannot answer, or the limiter's own small connection pool (4 connections, 500 ms wait, 2-second statements) is busy, limited routes return HTTP 503 with `Retry-After: 1` rather than letting requests through. Limited requests do not compete with signed-in vault requests for the main connection pool, but each refusal can hold a request thread for up to the 500 ms wait, so a large enough flood can still slow every route; keep the edge limits below in place. See the [application route set](../../apps/manager-api/src/main/java/dev/keynest/manager/http/ApiPaths.java) for the exact routes. A separate [login identifier policy](../security/controls/login-throttling.md) applies to admitted sign-in attempts on unreleased `main`.

Configure the limits with `KEYNEST_RATE_LIMIT_LIMIT`, `KEYNEST_RATE_LIMIT_WINDOW_SECONDS`, `KEYNEST_RATE_LIMIT_MAX_ENTRIES`, and `KEYNEST_RATE_LIMIT_MAX_FORWARDED_FOR_ENTRIES`. `KEYNEST_RATE_LIMIT_MAX_ENTRIES` bounds the windows of the whole installation, not of one instance. The API uses the direct socket peer by default. Behind a reverse proxy, set `KEYNEST_RATE_LIMIT_TRUSTED_PROXIES` to the proxy's documented addresses or CIDRs. Identity resolution walks from the nearest trusted hop to the first untrusted address. See the [deployment guide](deployment.md) for ingress requirements.

`KEYNEST_BOOTSTRAP_ENABLED` (default `true`) controls the one-time first-owner setup token that an empty installation writes to its log; set `false` when logs are forwarded to shared systems. See [first-owner bootstrap](../security/controls/first-owner-bootstrap.md).
