# Keynest threat model

**Status:** Original release review accepted in maintainer-approved PR #81; dated release evidence and subsequent implemented controls below

**Snapshot:** `3e203bb` (November 11, 2026)

**Review trigger:** Revisit for every new trust boundary, authentication or key-custody change, and before a public release.

**Companions:** [Product](../contributing/project/product.md), [AI architecture](../design/ai-and-agents.md), [database migration runbook](../operators/database-migrations.md), and ADRs [0001](../architecture/decisions/ADR-0001-crypto-model.md), [0003](../architecture/decisions/ADR-0003-keynest-seal.md), [0006](../architecture/decisions/ADR-0006-manager-vault-key-and-aad.md), [0007](../architecture/decisions/ADR-0007-session-token-storage-and-browser-transport.md), and [0008](../architecture/decisions/ADR-0008-versioned-database-migrations.md).

This is a source-informed threat model for the implemented Keynest libraries and Manager. It is not a penetration-test report, independent audit, compliance attestation, or proof that a deployment is secure.

The [November 24 maintenance review](../archive/security-reviews/maintenance-review-2026-11-24.md) records subsequent dependency evidence, follow-up to earlier source-review leads and remaining release/deployment gates. It preserves the historical snapshots below.

## Scope and evidence

In scope:

- `keynest-seal`, `keynest-policy`, and `keynest-generate` library behavior;
- Manager registration, login, logout, session authentication, and rate limiting;
- vault list, read, create, update, delete, and bounded secret reveal;
- tools endpoints, including development-only seal/open;
- PostgreSQL/H2 persistence, Flyway upgrades, backup, and restore expectations;
- browser-to-API transport, CORS, trusted proxies, logging, and runtime configuration.

After the original review, Keynest added [ephemeral BYOK policy explanation](../api/policy-explanations.md) and [local reminder simulation](../operators/expiry-reminders.md). Both are off by default. Agent/MCP tools, external reminder delivery, MFA, organization RBAC, recovery keys, and client-side zero-knowledge open remain outside the MVP.

Manager sends `Cache-Control: no-store` with successful registration and login responses to keep bearer tokens out of compliant browser and intermediary HTTP caches. The packaged Compose smoke checks both headers. Risks from JavaScript reading the bearer remain tracked under T02.

Registration validates email syntax and the normalized address length before creating an account. Sign-in rejects missing credentials with the generic authentication response. See T01 for the remaining account enumeration and rate-limit considerations.

New Manager accounts require at least 15 Unicode code points in the master password, following the minimum for password-only sign-in. Existing accounts keep their current passwords. The Vault item password policy applies separately. The account policy selection described in [ADR-0011](../architecture/decisions/ADR-0011-account-password-policy.md) governs authenticated tools and new or replaced Vault passwords. Account owners can choose custom requirements within bounded length and category settings. This does not weaken master-password registration requirements or change existing envelopes. Policy settings are plaintext account metadata, are served with no-store, and are never supplied to the built-in-policy AI explanation. Only the existing bounded repeated-character pattern is accepted; users cannot supply arbitrary regular expressions. [NIST SP 800-63B-4](https://pages.nist.gov/800-63-4/sp800-63b.html#passwordver)

The Java password generator reconciles required categories with the allowed charset, then permutes the candidate with Fisher–Yates using its existing CSPRNG before validation. This removes fixed leading category positions without claiming uniform sampling over every valid string or changing the separate browser generator. See [placement scope, reproducible tests and rollback](../libraries/generator-placement.md).

The rate limiter uses Spring's application-relative path matching and counts requests by configured route and resolved client. This keeps throttling consistent when Keynest runs under a servlet context path. The deployment limits under T09 and T13 still apply.

The H3 [central authentication boundary](controls/api-authentication.md) adds a primary API filter and an explicit matched-handler catalog before MVC binding. New/unclassified application handlers deny access, and an inventory test checks every controller mapping. Public/optional tool contracts and exact CORS are retained; controller/owner and bulk reauthentication/revocation checks remain. New servlets, filters or non-MVC transports require separate security review. This does not change the accepted bearer or introduce email/OIDC authentication.

The public password verification tool checks the Argon2id format and bounds the requested work before calling the native verifier. The bound is per request. See T13 for the remaining request-size and concurrency considerations.

Evidence reviewed for #43:

- application configuration, controllers, services, repositories, filters, and crypto-library paths at the snapshot above;
- the accepted ADRs and security regression tests landed through PR #80;
- a source scan for logger use, console output, stack-trace printing, request/response logging, and sensitive field names; the only console call found is Angular's bootstrap-failure `console.error`;
- rate-limit path coverage and proxy-identity behavior;
- the PostgreSQL migration and legacy-schema verification added by #79/#80.

## November 23 release boundary refresh

This update covers the source state `d065faf2515fc7b7ea8ee22eda2ea539b05a9418` and approved 0.1.0 version/documentation packaging. It preserves the original snapshot and does not claim a new independent security audit. Applicable accepted contracts now include account policy (ADR-0011), the portable container (ADR-0012), authenticated export (ADR-0013), receiving-key restore (ADR-0014), single-use authenticated transport (ADR-0015) and reviewed conflicts (ADR-0016).

Export uses owner-scoped bounded snapshots, immediate account-password verification, a separately entered backup passphrase, authenticated encryption and no-store responses. Restore authenticates and bounds the file before using its payload, derives the receiving owner from the session and reseals writes with receiving key/item context. Source identities do not grant authority. Identical/matched items default to Ignore; replacements require immutable reviewed target choices, fresh account authentication and explicit acknowledgment. Parent-account locking, state rechecks and atomic transactions coordinate application writers. See [ADR-0016](../architecture/decisions/ADR-0016-restore-conflict-resolution.md) for bounds, concurrency and compatibility.

Restore plans are limited to 64 per process, expire after five minutes and store digests/bindings and decisions rather than files or passwords. Preview/apply must reach the same process. Restart, expiry or changed receiving state requires a new review. Lost responses can leave an outcome uncertain; unsubscribing does not undo a server commit and the client never automatically retries apply. Native files require the backup passphrase and do not replace full PostgreSQL/retained-key recovery.

The public homepage tools operate on transient browser samples. Workspace routes are guarded, while API ownership/session checks remain the authorization authority. Browser cleanup is best effort; JavaScript strings and privileged browser/process memory cannot be reliably erased. No AI/agent access to Vault export/restore is added.

The November 23 logging scan covered production Java and Web TypeScript. The Java logger sites are `SecurityEventLogger` (fixed action/outcome/status and generated event ID/time) and the opt-in console reminder adapter (fixed simulation text). Web retains its bootstrap-failure `console.error`. No `System.out/err` or `printStackTrace` call was found in these production paths. This source scan does not verify external proxy/APM capture or arbitrary runtime logging overrides.

[Exact application-SHA CI](https://github.com/JordyNicholas/Keynest/actions/runs/45213003321) and the [maintainer's Chrome/Ubuntu and retained-key recovery report](../archive/mvp-release-evidence.md#november-23-maintainer-verification--native-restore-and-core-release-paths) provide separate automated/human evidence. Final source-SHA CI remains required before publication. The maintainer recorded release GO for the verified scope and documented limitations; public-host TLS/ingress verification, live BYOK, third-party migration, registry publication, SBOM/signing and independent auditing are not claimed by this source release.

## System and trust boundaries

```mermaid
flowchart TD
  browser["Manager Web\nUntrusted browser"] -->|"HTTPS + bearer"| edge["Reverse proxy / TLS\nDeployment boundary"]
  edge --> api["Manager API\nTrusted process"]
  api --> libs["Keynest libraries\nIn-process"]
  api --> db["PostgreSQL\nEnvelopes + metadata"]
  operator["Operator\nConfig + backups"] --> edge
  operator --> api
  operator --> db
```

The API and libraries are one trust zone. Compromise of the API process exposes configured key material and the server-side open path. Encryption at rest does not defend against that compromise.

| Boundary | Required assumption | Failure consequence |
| --- | --- | --- |
| Browser → edge/API | TLS terminates only at an operator-controlled endpoint; allowed origins are exact | Bearer or revealed-secret theft, response tampering |
| Direct peer → API | Forwarding headers are ignored unless the direct peer is in an explicit trusted CIDR | Rate-limit identity spoofing |
| API → database | Private authenticated network; least-privileged DB credential; backups protected | Envelopes, account hashes, session digests, and sensitive metadata disclosed or modified |
| Operator → runtime | Secrets supplied outside source control; demo values never used for deployment | Universal vault disclosure or service impersonation |
| API → optional provider | Read-only ephemeral BYOK explanation is disabled by default; fixed-destination adapter and ADR-0010 bound opt-in processing | Third-party policy/provider-credential processing if enabled; live-provider evidence remains pending |

## Security objectives

1. Plaintext vault passwords, master passwords, raw session bearers, vault keys, and future provider credentials never appear in durable storage, logs, telemetry, prompts, or model output. The one exception is the opt-in keyring file (ADR-0026), the owner-only key store in the Keynest state directory, which is never logged and never part of the database.
2. An authenticated user can access only their own vault rows; existence of another user's row is not disclosed.
3. Seal v1 rejects unsupported version/algorithm values and fails authentication for ciphertext, tag, nonce or caller-AAD mismatch. The header key ID is an unauthenticated routing hint, not an authorization or integrity claim; see ADR-0003.
4. Authentication and reveal endpoints minimize brute-force, caching, browser-persistence, and proxy-spoofing exposure.
5. Schema changes and key-dependent data are recoverable through reviewed, tested migrations and operator backups.
6. Deterministic server code—not a model, client, or proxy header—decides authorization and policy enforcement.

Availability against a large distributed denial-of-service attack, protection from a malicious host/operator, zero knowledge, hardware-backed key custody, and organization-grade isolation are not current guarantees.

## Assets and data classification

| Asset | Classification | Storage / handling |
| --- | --- | --- |
| Master password and candidate passwords | Critical secret | Request memory only; Argon2id hash persisted for the master password |
| Vault plaintext | Critical secret | Created/opened in API memory; AES-256-GCM envelope persisted |
| Vault key and demo key | Critical secret | Runtime configuration/process memory; never database state. With the opt-in keyring (ADR-0026, off by default), the master keys and the imported vault key also live in `keyring/keyring.v1` in the Keynest state directory: mode `0600` in a `0700` directory owned by the API user, outside the database and its backups. Per-user data keys are stored in the database only wrapped under a master key, and unwrapped only in a bounded, idle-evicted memory cache |
| Raw session bearer | High secret | Returned once and held in browser `sessionStorage`; never persisted server-side |
| Session digest and password hash | High security data | Database; not authentication responses or logs |
| Envelope bytes and backups | High security data | Database/backup; confidentiality depends on separation from key material |
| Email, label, URL, username, policy, timestamps | Sensitive metadata | Currently plaintext in database and API responses scoped to the owner |
| IP address and actor/resource identifiers | Sensitive telemetry | Use only when operationally necessary and subject to retention controls |

## Threat register

Risk describes the remaining release concern after the listed implemented controls. `Open` means a documented control or operational verification is still required; it does not mean the scenario is currently exploitable.

| ID | Threat | Implemented controls | Residual risk / required action | Risk |
| --- | --- | --- | --- | --- |
| T01 | Login brute force and account enumeration | Argon2id verification on both admitted known/unknown nonblank login paths; generic failure; bounded client/route limiter plus process-local per-(identifier, client) and per-identifier failure budgets; the identifier cooldown refuses only clients without a previous successful sign-in (#395) | No constant-time or distributed guarantee. An attacker can temporarily lock out a target from new networks (known networks keep working) or fill bounded capacity; a shared NAT with the owner adds one pair budget per cycle; restarts/replicas reset or multiply budgets. Registration no longer distinguishes an existing email: direct registration answers `410` for every address, and email signup answers the same `202` without consulting account existence ([ADR-0021](../architecture/decisions/ADR-0021-verified-email-activation.md)). Add edge/shared enforcement. See [work-path scope](controls/login-verification.md), [admission limits/rollback](controls/login-throttling.md) and [cross-owner availability/recovery](controls/availability.md) | Medium, open |
| T02 | Bearer theft through XSS or malicious dependency | 256-bit opaque bearer; tab-scoped `sessionStorage`; seven-day expiry; logout revocation; legacy `localStorage` cleared; [production Web CSP/header controls](controls/web-csp.md) with [real browser fixtures](controls/web-csp-verification.md) | JavaScript can still read the bearer and XSS may act as the user. The [cookie/CSRF reassessment](../design/browser-transport/ADR_0007_REASSESSMENT.md) is accepted as a design boundary (#279, #353). An opt-in, off-by-default browser cookie lifecycle exists for #413 ([operator page](../operators/browser-sessions.md)); when enabled it grants CSRF-checked cookie authority only for Vault item reads, reveal, create, edit/rotate and delete, and lets the policy tools select the account policy when the CSRF header is sent (slice 6), and export and restore through the typed browser paths with password proof, session-bound restore plans and fresh per-step session checks (slice 7), the account password policy and AI explanations (slice 8a), owner email verification bound to the initiating session (slice 8b), and password change and logout-all through the `/browser/password` and `/browser/logout-all` lifecycle routes with current-password proof, revocation of every prior session and fresh cookie issuance (slice 8c). Only a Web build made with `KEYNEST_SESSION_TRANSPORT=browser-cookie` uses it (HttpOnly cookie, CSRF in memory, no stored credential). An isolated HTTPS CI fixture checks cookie attributes, no-store, Origin and form refusals, cross-tab sign-out, delayed-response ordering, adding, renaming and deleting an item through the cookie Web, the clear route, rollback mode and that bearer paths still pass. On December 9, 2026 the owner ran the [test deployment](../operators/test-deployment.md) on a real HTTPS ingress (one API instance behind a one-origin proxy; Chrome and Edge on Windows): the ingress checker passed in both modes, the walkthrough passed, and the switch, rollback and rollback check passed (#278). The mode stays off by default and T02 stays open until it can default on (roadmap D1). Not yet verified: Firefox, Safari and more than one API instance. Review the transport migration before public Internet deployment | High, open |
| T03 | Database disclosure yields active sessions | Only SHA-256 token digests are stored; raw bearers have 256 bits of entropy | A live bearer stolen elsewhere remains usable until logout/expiry; bounded scheduled expired-row cleanup does not revoke active sessions. Owner-wide revocation and [password change/session replacement](../architecture/decisions/ADR-0018-account-password-change.md) require fresh password proof. Restoring an older database can restore earlier credential/session state. In-flight operations/future valid sign-ins are not retrospectively blocked. See [revocation boundaries](../architecture/decisions/ADR-0017-owner-wide-session-revocation.md) and [cleanup limits](controls/session-cleanup.md) | Low |
| T04 | Cross-tenant vault access or existence leak | Owner-scoped item queries and foreign keys; two-user negatives cover CRUD/reveal and bounded export/restore; misses return 404. With per-user data keys (ADR-0026), an item's data key is looked up only among its owner's keys, the wrapped key is bound to its user, and an item naming another user's key is refused | Continue isolation checks for future notification, agent and admin paths | Low |
| T05 | Envelope substitution, tampering, or wrong-context open | AES-256-GCM; versioned owner/item/policy AAD for new and resealed rows; unknown AAD versions fail closed; golden/negative tests; Seal v1 and v2 known answers. Seal v2 (ADR-0024) authenticates the envelope header, and cross-version substitution fails authentication. The operator-enabled migration moves every row to v2 with item AAD v1 (legacy rows included). The operator format floor (`keynest.vault.seal-floor=v2`, configuration only) refuses v1 on every read, and startup refuses it while rows are pending. With the keyring on, an envelope naming a master key, a malformed data key ID or a data key its owner does not have is refused with a fixed message. The keyring migration moves each row to one target (Seal v2, item AAD v1, the owner's data key) and never back; with `keynest.keyring.legacy-floor=refuse` the legacy key is not used (its bytes stay in the keyring file until a later removal step), reads under it are refused, and startup refuses rows still under it | Until an operator migrates and raises the floor, the defaults keep v1 writes, legacy rows that bind only the policy ID, and v1 downgrade. The v1 header (key ID) is unauthenticated. Same-format rollback to an older envelope of the same item stays undetected | Medium; low for the substitution cases once migrated with the floor raised. Same-format rollback stays open |
| T06 | API process or host compromise exposes every vault item | Key is separate from DB; deployed profiles reject missing/demo key; buffers are cleared best-effort | One server-wide key and server-side open make process compromise critical. Per-user wrapped data keys (ADR-0026, opt-in keyring) limit how much one key encrypts and separate users' keys, but the server still unwraps them, so process compromise stays critical. An upgraded installation moves its existing items to data keys with the opt-in keyring migration | High, accepted MVP limitation |
| T07 | Database or backup disclosure exposes metadata | Secrets remain envelopes; password hashes use Argon2id; token digests are not bearers | Labels, URLs, usernames, emails, timing, and policy metadata are plaintext. Encrypt/minimize metadata only through a versioned design; protect backups separately from keys | Medium, open |
| T08 | Demo key or demo decrypt endpoint reaches production | The standalone API binds to loopback by default. The Docker profile has no key default and disables tool seal/open by default. `prod` and `production` reject the demo vault key. With the keyring on, the imported demo key keeps a demo mark, and `prod`, `production` or a missing demo opt-in refuse a keyring holding it even after the environment key is removed | Local Compose uses public demo credentials and keys. Verify active profiles, host port bindings, and ingress before deploying | Medium, operational |
| T09 | Forged forwarding headers bypass throttling, or client/route cardinality exhausts limiter capacity | Direct peer by default; explicit trusted CIDRs; right-to-left hop resolution; header/hop/map bounds. A full client/route table prunes expired windows, then fails closed with 429 for a new key; no unexpired window is evicted | Filling the table can deny other legitimate clients until capacity is reclaimed; competing traffic can sustain denial. Fixed windows/state are process-local, reset on restart and multiply across replicas. Proxy trust can be misconfigured. See [recovery and shared-edge requirements](controls/availability.md) | Medium, open |
| T10 | Public tools become password oracle or secret-ingestion surface | Validate, hash-password, and verify-password are rate-limited. Demo seal/open are gated. No application request logging | Validate/hash/verify accept secret candidates and generate returns a secret. Document intended exposure, bound request sizes, and consider authentication or deployment-level restriction | Medium, open |
| T11 | Logs, traces, errors, or support artifacts leak secrets | Fixed-field security outcomes and opt-in fixed-text reminder simulation; no payload logging found in the November 23 production-source scan; Angular reports bootstrap failure | Framework debug logging, proxy access logs, APM auto-capture, heap dumps, or future code can reintroduce leakage. Enforce the logging rules below and review every sensitive PR | High, open process control |
| T12 | Migration or rollback corrupts/loses data | Flyway checksummed migrations; Hibernate validation; H2 legacy-upgrade and PostgreSQL 16 integration tests; backup/preflight/single-instance runbook | V2 is not application-only reversible; untested operator backups or loss of the vault key make envelopes unrecoverable. With the opt-in keyring, losing the state directory loses the keyring: startup refuses vault rows with no keyring file and no environment key, a damaged keyring file refuses startup and is never regenerated, a changed environment key refuses startup, and one instance at a time holds the directory's lock. Once per-user data keys exist, a missing keyring file refuses startup even with the environment key set, and the keyring cannot be switched off, a keyring that lacks a master key wrapping a stored data key (a wrong backup restored) refuses startup, and legacy rows that reappear never move writes back to the legacy key. The keyring migration resumes from the rows after a restart and takes the owner's lock per row; the legacy floor needs the Seal floor first and refuses startup while any row uses the legacy key, judged from the envelope bytes. The keyring backup command comes in a later ADR-0026 step. November 23 local retained-key recovery passed; each operator must still rehearse its own recovery | High, operational |
| T13 | Oversized/malformed requests or shared crypto saturation cause denial of service across owners | Selected POST routes are rate-limited; HTTP verification bounds per-request work, and sign-in and first-owner setup read at most 400 KiB + 1 byte of their bodies (#405). Nonqueued process-local Argon2 slots bound concurrent password work; anonymous work cannot use the slot reserved for signed-in work and is capped per client, and each owner may hold at most two slots (#395); an operation reaching full capacity gets generic 503. Slots release when work exits, including failure | Anonymous floods no longer deny signed-in password work, but signed-in owners (or attacker-registered accounts) can still compete for the reserve, and a distributed anonymous flood can still saturate login and public tools. Earlier input/auth/admission gates can return other statuses; saturation does not force every HTTP request to return 503. Request/body/read deadlines, parsing costs and aggregate replicas still require deployment controls; no fairness or hard completion deadline is guaranteed. See [source/tests, recovery and operator limits](controls/availability.md) | Medium, open |
| T14 | CORS/TLS/proxy deployment error exposes API | Exact configured CORS origins; bearer sent in `Authorization`; no cookie-auth CSRF surface unless the opt-in browser session is enabled, where every cookie use needs the configured Origin (on unsafe methods), same-origin Fetch Metadata when sent, and a session-bound CSRF header ([operator page](../operators/browser-sessions.md)); forwarding headers untrusted by default | TLS is external; wildcard headers are allowed for configured origins; origin lists and proxy topology need deployment verification | Medium, operational |
| T15 | Vulnerable dependency or build workflow compromises release | Java and Angular builds, source inventories with OSV matching, pinned GitHub Actions, and Java static analysis run in CI. See [dependency scanning](dependency-scanning.md) and [quality gates](../contributing/quality/README.md) | Image scanning, artifact signing and an independent audit remain outside this evidence | High, open release hardening |
| T16 | Future AI/provider/agent feature leaks secrets or grants model authority | ADR-0010 limits the optional runtime to one read-only explanation of a built-in policy with an ephemeral provider key; agent/MCP runtime is deferred | Live-provider verification remains pending. Accepted follow-on design boundaries are [ADR-0019](../architecture/decisions/ADR-0019-ai-egress-boundaries.md) and [ADR-0020](../architecture/decisions/ADR-0020-agent-trust-boundaries.md); implementation, adversarial tests and roadmap prerequisites still gate later workflows | High, gated |
| T17 | Future notifications copy plaintext into an outbox/provider | The outbox stores item references and expiry timestamps. The opt-in console adapter emits a fixed simulation event | External delivery remains deferred pending verified recipient consent, redaction, and transport review | Medium, gated |
| T18 | Native backup theft or offline passphrase guessing | Authenticated passphrase-protected container, bounded Argon2id parameters and strict decoding | File possession permits offline guessing; choose a strong distinct passphrase and retain it separately. Passphrase loss is unrecoverable | High, custody limitation |
| T19 | Wrong-target, stale or replayed restore changes Vault | Safe Ignore defaults, owner/session/file/state-bound single-use plans, explicit target/acknowledgment, parent locks and atomic writes | Plans are process-local; direct SQL writers are outside coordination. Lost commit acknowledgments require refresh/review, never automatic replay | Medium, operational |
| T20 | Log reader or race winner creates the first owner of a fresh installation | One-time 256-bit setup token logged once only while no user or claim row exists; 60-minute per-process window; wrong tokens rate-limited and never invalidating; single-row claim table gives one winner and durable closure; `KEYNEST_BOOTSTRAP_ENABLED=false` ([control](controls/first-owner-bootstrap.md), ADR-0023) | Anyone with log access during setup can create the owner; restarts open new windows while empty; status reveals an empty installation | Low, accepted |
| T21 | Development log mail transport leaks activation links | `keynest.verification-mail.transport=log` is never automatic and fails startup unless the `dev` profile is active, `prod` and `production` are not, no SMTP setting is present and the Web origin is loopback HTTP; WARN banner on every start; no shipped Compose/image/hosting file activates `dev` or forwards the setting (test-guarded) ([control](../operators/verification-mail.md#development-log-transport), ADR-0023 §5) | Anyone with log access can activate pending signups or verify owner email while it is enabled; a `dev` API bound to a non-loopback interface or behind a tunnel is still reachable, because the origin check does not prove isolation | Low, accepted (development only) |
| T22 | Recorded TLS traffic is decrypted later by a quantum computer ("harvest now, decrypt later") | Stored data uses symmetric primitives that keep adequate strength against known quantum attacks (Argon2id; AES-256-GCM Seal envelopes; SHA-256 digests), so nothing at rest depends on public-key cryptography. Operator guidance asks the TLS ingress to offer hybrid `X25519MLKEM768` key exchange ([ingress guide](../operators/https-ingress.md#post-quantum-key-exchange-at-the-ingress)). New public-key uses must include a post-quantum or hybrid option, or a recorded classical choice with a migration trigger (roadmap D11, #415) | TLS to browsers is external: an ingress without hybrid key exchange leaves sign-in passwords and revealed secrets in transit exposed to later decryption, and the HTTPS ingress checker (#333) does not verify the negotiated group. Keynest's own outbound TLS runs on Java 21 JSSE without hybrid groups until JEP 527 is available, so traffic on those connections is exposed too: AI provider keys, SMTP credentials, and remote database traffic and authentication (SCRAM does not send the password, but a recorded exchange still allows offline guessing) | Medium, operational |

## Logging and diagnostic-data policy

Container hardening in #90 runs the API as UID/GID 10001 with read-only root, bounded writable temporary storage, dropped capabilities, no-new-privileges and CPU/memory/PID/core limits in Compose. Local ports bind to loopback. Image defaults disable JVM attach, automatic OOM heap/core dumps and fatal-error files. Privileged host/process memory access and deliberate operator overrides remain outside these controls; `/tmp` allows native-library execution for Argon2/JNA. See [Compose runtime controls](../operators/local-setup.md#api-runtime-controls).

The health hardening in #82 opts in only read-only Actuator health access, hides components/details, disables discovery and JMX exposure, and separates process liveness from database readiness. Integration tests cover database failure/recovery and diagnostic endpoint denial. This limits HTTP diagnostic disclosure; operator-supplied configuration and telemetry still require deployment verification.

Web deployment configuration in #85 replaces the cloud-host placeholder with a same-origin default and a validated public build variable. The destination receives bearer tokens and vault requests; operators must control its origin. Validation rejects credentials, query/fragment data, protocol-relative URLs and non-loopback HTTP, but cannot establish that an HTTPS host is trustworthy. Rebuild after changing destinations and verify routing/CORS before sign-in.

The #43 Java source review found no `Logger`, `@Slf4j`, `System.out/err`, `printStackTrace`, application request/response logging, or code that deliberately records passwords, plaintext, envelopes, keys, authorization headers, or tokens. Manager Web retains Angular's generated bootstrap-failure `console.error`; it does not log HTTP payloads. Spring/Flyway/Hibernate startup logs still exist, and deployment infrastructure may add access logs or telemetry outside this repository.

Never record:

- request or response bodies on auth, tools, vault, provider, agent, export, or notification routes;
- `Authorization`, cookies, raw or digested session tokens, password hashes, password candidates, generated secrets, plaintext, envelope bytes/Base64, vault keys, provider credentials, or recovery material;
- URL query strings when they may contain user input;
- email, vault label, target URL, username, or full IP address by default;
- decrypted heap dumps, database snapshots, or failing fixtures in CI artifacts and PR comments.

Permitted security events use an allowlist: stable event name, UTC timestamp, outcome/reason code, route template, deployment instance, and opaque actor/resource identifiers only when necessary. Do not use record/object `toString()` on sensitive request, entity, envelope, or configuration types. Correlation IDs must be random and must not reuse credentials or user data.

Production operators must keep HTTP body/header capture and framework request-detail logging disabled, omit query strings and sensitive headers from proxy access logs, restrict actuator exposure, protect diagnostics with separate access controls, disable or tightly control heap dumps, define retention, and test redaction in the actual telemetry stack. A future audit implementation requires its own schema and tests; this review does not claim a durable audit log.

## Verification before public release

- Run Java 21/25, Angular, PostgreSQL, migration, tenant-isolation, AAD, session, reveal-cache, and proxy tests on the release commit.
- Re-run the logging scan and review every new log/metric/trace field introduced after this snapshot.
- Exercise login abuse through the real reverse proxy and confirm the resolved client identity and shared/edge limits.
- Verify TLS, exact CORS origins, inactive demo tools, non-demo vault key, restricted actuator endpoints, request-size/time limits, and sanitized access logs in the release topology.
- Restore a database backup and its separately preserved vault key, then reveal a pre-backup item and record only pass/fail evidence.
- Scan dependencies and container images; produce an SBOM and resolve release-blocking findings.
- Verify AI-disabled core journeys and default-off reminder settings. Keep external email and agent tools outside the MVP. If live BYOK is enabled for release, attach reviewed egress, redaction and failure-path evidence under ADR-0010.

## Residual-risk decisions

The maintainer must explicitly accept or resolve T02, T06, T11, T12, T15, and any newly introduced high-risk item before a public release. T16 and T17 are feature gates: absence of their design and tests means those features do not ship. Medium operational risks require documented deployment checks and honest known-limitations notes.

Any change to encryption/AAD, key custody, authentication/session transport, authorization, reveal/export, logging/telemetry, migrations/backups, provider egress, or agent capabilities must update this model or state why its assumptions and risk ratings remain valid.
