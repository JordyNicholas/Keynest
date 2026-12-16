# Security events

Manager emits a fixed-field `security_event` line through logger `dev.keynest.manager.security.SecurityEventLogger`. See accepted [ADR-0009](../architecture/decisions/ADR-0009-sanitized-http-security-events.md) for the scope and limits of the log line; [ADR-0027 §7](../architecture/decisions/ADR-0027-shared-security-state.md#7-durable-security-events) adds the database copy below.

| Field | Source |
| --- | --- |
| `schema_version` | Constant `1` |
| `event_id` | Server-generated UUID; never a client correlation ID |
| `occurred_at` | Server-generated UTC instant |
| `action` | Fixed enum: REGISTRATION_REQUEST/ACTIVATE, OWNER_VERIFICATION_REQUEST/CONFIRM, AUTH_REGISTER/BOOTSTRAP/LOGIN/LOGOUT/LOGOUT_ALL/PASSWORD_CHANGE/ME, VAULT_LIST/READ/CREATE/UPDATE/DELETE/REVEAL, VAULT_EXPORT_PREVIEW/DOWNLOAD, VAULT_RESTORE_PREVIEW/APPLY, VAULT_BATCH_DELETE, VAULT_HEALTH_CHECK (the Vault health report, ADR-0028; outcome only), AUTH_SECOND_FACTOR (the code step of a sign-in with a second factor, ADR-0029) or AUTH_SECOND_FACTOR_RECOVERY_CODE (the same step finished with a recovery code), SECOND_FACTOR_SETUP/ENABLE/RECOVERY_CODES/DISABLE (turning the second factor on, new recovery codes, turning it off; ADR-0029; outcome only, never a code or secret), AI_POLICY_EXPLAIN, BROWSER_BOOTSTRAP/LOGIN/LOGOUT (opt-in browser sessions, #413), KEYRING_ROTATION_SCHEDULED (a scheduled master key rotation run, ADR-0026 §3; not an HTTP request), VAULT_ANCHOR_MISMATCH (a vault row differs from its owner's rollback anchor, ADR-0025), VAULT_ANCHOR_REANCHOR (a confirmed start accepted the database as the anchor, ADR-0025 §4) or VAULT_ANCHOR_COMPACTION (a scheduled compaction of the anchor logs, ADR-0025 §2) |
| `outcome` | SUCCESS (2xx), REJECTED (4xx), ERROR (5xx/escaping exception), OTHER. For KEYRING_ROTATION_SCHEDULED: SUCCESS when the run rotated, REJECTED when it was skipped for a missing backup confirmation or a full keyring, ERROR when another keyring job kept it busy or it failed |
| `http_status` | Observed response status, or synthetic 500 for an escaping exception; `0` for KEYRING_ROTATION_SCHEDULED and the three anchor events, which have no request |

No request or response payload, path, query, header, exception, token, user/resource identifier, IP or vault metadata is read into the log entry. IDs in item paths are used only to match a route shape; they are not emitted. Unsupported methods, unknown/malformed item paths, public tools/health and asynchronous requests do not emit events. Four events are not HTTP observations. KEYRING_ROTATION_SCHEDULED carries the same fixed fields and no key ID, code or count. VAULT_ANCHOR_MISMATCH (outcome REJECTED) adds `item_id` and `mismatch` (older, newer, changed, unknown or missing), once per item and kind in a process, and never a user, label, digest or secret. VAULT_ANCHOR_REANCHOR (outcome SUCCESS) adds counts only: `users`, `items`, `users_without_log`, `unverifiable_logs` and one count per mismatch kind; never an ID, digest or the one-time code. VAULT_ANCHOR_COMPACTION adds counts of user logs only: `compacted`, `below_threshold`, `busy` (a write kept the lock, or the run was interrupted) and `failed` (left as they were); its outcome is SUCCESS, ERROR when a log could not be compacted, or REJECTED with zero counts when a keyring job kept running and the run was skipped.

These are synchronous HTTP observations. They are not transaction-commit evidence or a complete attack history. An escaping exception may be handled later with a different final response. Runtime logging failures do not change the request outcome; event delivery is best-effort. Async event support remains future work.

## Events kept in the database (ADR-0027 part 7)

Since V23 every event is also written to the `security_events` table, with the same event ID and time as its log line ([ADR-0027 §7](../architecture/decisions/ADR-0027-shared-security-state.md#7-durable-security-events)). Every API instance writes to the same table.

| Column | Content |
| --- | --- |
| `event_id`, `schema_version`, `occurred_at`, `action`, `outcome`, `http_status` | The log line's fixed fields, as above |
| `account_id` | For a signed-in request, the account ID of its owner (owner decision D23): the owner that central authentication resolved for a bearer or browser-cookie request, or, for the browser session, sign-out, sign-out-everywhere and password routes, the owner of the cookie session once it and its CSRF check pass. Empty for everything else: a failed or successful sign-in, registration and first-owner setup (the account appears on its next request), a public route such as `POST /api/v1/auth/logout`, a request refused before authentication (by CORS, a one-at-a-time guard or a rate limit) and every background event. It is never in the log line. |
| `item_id`, `mismatch` | VAULT_ANCHOR_MISMATCH only |
| `counts` | VAULT_ANCHOR_REANCHOR and VAULT_ANCHOR_COMPACTION only: their counts as `name=value` pairs, in the log line's order |

- **Fixed fields only.** The extra fields are checked against a fixed list before an event is queued: a mismatch kind outside older, newer, changed, unknown and missing, an unknown count name or a negative count is not stored (its log line is still written). A row never holds an email address, a client address, a path, a header, a label or a secret.
- **Never in the way of a request.** A request only puts its event on a bounded in-process queue (10,000 events). One background thread per instance writes the queue about once a second, in batches of up to 500, each in one transaction, with a 10-second statement timeout. When the queue is full, or a batch cannot be written (for example while the database is down), its events and everything still queued behind them are dropped and counted, and the instance logs `Security events not stored: N dropped since the last warning` at most once a minute. A clean stop writes what is still queued, unless the writer is still busy after 10 seconds; then the rest is dropped and counted so the stop is not held. Writing takes no lock on account rows. A response is never delayed or changed by this.
- **The log stays the complete copy.** A dropped row still has its log line, and so does a row lost to a database restore from an older backup, including anchor mismatch events. Keep the log for those. Turning the log line off (below) does not stop the rows.
- **Retention.** `keynest.security-events.retention` (`KEYNEST_SECURITY_EVENTS_RETENTION`, default `90d`, from `1d` to `3650d`; an invalid value stops startup). Five minutes after each start and then once a day, one instance at a time (job lease `security-event-retention`) deletes events whose time, as the instance recorded it, is older than the database's current time minus the retention. It deletes 5,000 rows at a time until none are left, up to 10 million rows a run; a run that reaches that limit logs a warning and the next run continues.
- **Deleted accounts.** Keynest has no account deletion yet. When an account row is deleted, its events stay: an event still queued is stored without the account, and the next daily retention run removes the account ID from older events. There is no foreign key, because its check would lock the owner's row, which sign-in and password changes also lock.
- **Not claimed.** These rows are not proof that a change committed and not a complete attack history: an event may be dropped, and anyone with database access can change or delete rows. They are not tamper-evident audit. There is no screen for owners or administrators yet.

Operators must restrict log access and database access, bound log rotation/retention, and review collector destinations. Keep body/header capture and secret-bearing diagnostic logging disabled in proxy/framework/APM layers. Do not add user data to MDC or logger patterns or route this stream to models by default. Retention and back-pressure of the log are controlled by the chosen logging backend; the database copy has its own retention above.

To suppress the log line explicitly (the database rows are still written):

```properties
logging.level.dev.keynest.manager.security.SecurityEventLogger=OFF
```

The privacy and residual-risk rules in the [threat model](threat-model.md) still apply. Tests assert actual captured log contents with synthetic secret sentinels, error handling and rate-limit outcomes; release verification must repeat these checks after future route/logging changes.
