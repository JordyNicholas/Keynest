# HTTP security events

Manager emits a fixed-field `security_event` line through logger `dev.keynest.manager.security.SecurityEventLogger`. See accepted [ADR-0009](../architecture/decisions/ADR-0009-sanitized-http-security-events.md) for the scope and limits.

| Field | Source |
| --- | --- |
| `schema_version` | Constant `1` |
| `event_id` | Server-generated UUID; never a client correlation ID |
| `occurred_at` | Server-generated UTC instant |
| `action` | Fixed enum: REGISTRATION_REQUEST/ACTIVATE, OWNER_VERIFICATION_REQUEST/CONFIRM, AUTH_REGISTER/BOOTSTRAP/LOGIN/LOGOUT/LOGOUT_ALL/PASSWORD_CHANGE/ME, VAULT_LIST/READ/CREATE/UPDATE/DELETE/REVEAL, VAULT_EXPORT_PREVIEW/DOWNLOAD, VAULT_RESTORE_PREVIEW/APPLY, VAULT_BATCH_DELETE, AI_POLICY_EXPLAIN, BROWSER_BOOTSTRAP/LOGIN/LOGOUT (opt-in browser sessions, #413), KEYRING_ROTATION_SCHEDULED (a scheduled master key rotation run, ADR-0026 §3; not an HTTP request), VAULT_ANCHOR_MISMATCH (a vault row differs from its owner's rollback anchor, ADR-0025), VAULT_ANCHOR_REANCHOR (a confirmed start accepted the database as the anchor, ADR-0025 §4) or VAULT_ANCHOR_COMPACTION (a scheduled compaction of the anchor logs, ADR-0025 §2) |
| `outcome` | SUCCESS (2xx), REJECTED (4xx), ERROR (5xx/escaping exception), OTHER. For KEYRING_ROTATION_SCHEDULED: SUCCESS when the run rotated, REJECTED when it was skipped for a missing backup confirmation or a full keyring, ERROR when another keyring job kept it busy or it failed |
| `http_status` | Observed response status, or synthetic 500 for an escaping exception; `0` for KEYRING_ROTATION_SCHEDULED and the three anchor events, which have no request |

No request or response payload, path, query, header, exception, token, user/resource identifier, IP or vault metadata is read into the log entry. IDs in item paths are used only to match a route shape; they are not emitted. Unsupported methods, unknown/malformed item paths, public tools/health and asynchronous requests do not emit events. Four events are not HTTP observations. KEYRING_ROTATION_SCHEDULED carries the same fixed fields and no key ID, code or count. VAULT_ANCHOR_MISMATCH (outcome REJECTED) adds `item_id` and `mismatch` (older, newer, changed, unknown or missing), once per item and kind in a process, and never a user, label, digest or secret. VAULT_ANCHOR_REANCHOR (outcome SUCCESS) adds counts only: `users`, `items`, `users_without_log`, `unverifiable_logs` and one count per mismatch kind; never an ID, digest or the one-time code. VAULT_ANCHOR_COMPACTION adds counts of user logs only: `compacted`, `below_threshold`, `busy` (a write kept the lock, or the run was interrupted) and `failed` (left as they were); its outcome is SUCCESS, ERROR when a log could not be compacted, or REJECTED with zero counts when a keyring job kept running and the run was skipped.

These are synchronous HTTP observations. They are not durable audit records, transaction-commit evidence, authenticated actor attribution or a complete attack history. An escaping exception may be handled later with a different final response. Runtime logging failures do not change the request outcome; event delivery is best-effort. Async event support and durable/attributed auditing remain future work.

Operators must restrict log access, bound rotation/retention, and review collector destinations. Keep body/header capture and secret-bearing diagnostic logging disabled in proxy/framework/APM layers. Do not add user data to MDC or logger patterns or route this stream to models by default. Retention and back-pressure are controlled by the chosen logging backend; this change installs no sink or retention service.

To suppress this logger explicitly:

```properties
logging.level.dev.keynest.manager.security.SecurityEventLogger=OFF
```

The privacy and residual-risk rules in the [threat model](threat-model.md) still apply. Tests assert actual captured log contents with synthetic secret sentinels, error handling and rate-limit outcomes; release verification must repeat these checks after future route/logging changes.
