# Browser HTTP boundary components — implementation candidate

**Scope:** a focused part of #370 after approved #368 / PR #369. These package-private components are not registered as routes, filters, configuration beans or a browser mode. Public authentication/issuance remains bearer-only. The complete #370 lifecycle, typed caller integration, operator selection and Web/HTTPS acceptance remain pending.

## Admission is not authentication

`BrowserHttpAdmission` takes one trusted canonical HTTPS origin at construction. It rejects paths, userinfo, query/fragment, trailing host dots, noncanonical case/ports and incomplete origins with a fixed cause-free configuration error. Request Host, Origin and forwarding values cannot choose its configuration or enable cookies. This is an internal validator, not implemented operator-property binding or a claim of trusted proxy/TLS enforcement.

The admission result contains an explicit control operation and the existing parser's optional redacted credential candidate. It grants no identity, CSRF proof, freshness, body access or mutation permission. A future outer edge must set no-store/error controls before calling it, retain bounded request/client-IP admission, enforce actual selected mode, repeat fresh persisted namespace checks and use the explicit handler catalog. No controller can treat this result as an authenticated session.

| Check | Component behavior |
| --- | --- |
| Request target | Only the six accepted bootstrap/login/session/logout/logout-all/password control paths, with exact method and context-relative raw URI. Encoded, semicolon, trailing-slash, unknown and traversal aliases do not acquire a control grant. All query strings, redispatch types and already-started async processing refuse. |
| Origin | POST requires exactly one ASCII, bounded header equal to the trusted canonical origin. Discovery GET may omit Origin, as normal same-origin Fetch does; a presented Origin must still match exactly. Null, hostile and sibling-site origins refuse; Host/forwarding headers do not substitute. |
| Fetch Metadata | If present, one same-origin site, cors/same-origin mode and empty destination; navigation, forms, sibling/cross-site and user-navigation metadata refuse. Missing metadata does not replace POST Origin checks or maintained CSRF comparison on protected reads. |
| Browser/security headers | Bootstrap requires the exact browser marker. Duplicate marker, Origin, CSRF, metadata, Authorization, content/framing fields refuse. A CSRF header is bounded here; maintained comparison remains mandatory at the appropriate protected branch. |
| Body framing | POST requires JSON with supported UTF-8 charset, no content encoding; conflicting length/transfer framing, repeated lengths and unsupported transfer encodings refuse. Discovery GET accepts no body/content type/transfer encoding. Actual stream byte limits are independently enforced by the reader. |
| Credential selection | Reuse the approved strict canonical parser and aggregate Cookie budget. Browser controls never select bearer authority or fall back between types. Bootstrap can carry no credential, a bootstrap or a cookie session; login can carry bootstrap or session candidates; other controls need a session candidate. |

Discovery GET without Origin still requires a live cookie and matching maintained CSRF comparison before identity is granted; optional metadata is never authentication. This follows the accepted GET contract and the [Fetch Origin-header algorithm](https://fetch.spec.whatwg.org/#origin-header), checked November 30, 2026. No script-set Origin workaround or GET-to-POST route change is introduced.

A login session **candidate** is intentionally not classified as live here: the future dispatcher must resolve it freshly, return 409 for a live session or 401 for stale authority, and never downgrade it into bootstrap sign-in. Initial bootstrap is the sole selected CSRF exemption; reuse/discovery has its accepted explicit origin/browser-header/empty-body contract. Unknown or ordinary requests never allocate state through these components. Existing public signup/activation, bearer issuance and owner endpoints still need their separate typed transport/CSRF rules before any mode is enabled.

## Bounded bodies after admission and CSRF

`BrowserHttpInput` has explicit shapes: empty object (256 bytes), email/password login, current-password revocation and current/new-password replacement (each at most 400 KiB). Nonempty shapes require exactly their named string fields, reject unknown/duplicate/missing/null/nested/trailing content, cap email at 320 UTF-16 units and passwords at 32,768 units, and reject invalid UTF-8 or unpaired surrogate escapes. Password eligibility, minimum length and hashing remain use-case policy, not this reader's authority.

The byte budget is enforced against both declared length and actual bytes read, including unknown/chunked lengths. JSON exception bodies/causes never escape. Scratch bytes and successful decoded scratch text are cleared; failed partially parsed values are cleared, and close clears every owned field. The inbound representation has redacted text output and refuses borrowing after close. A trusted synchronous caller may borrow an array only for a consuming use case. Login adapts into the existing immutable credentials strings; parser/framework/servlet strings cannot provide a complete JVM memory-erasure guarantee.

Call the reader only after outer admission and required maintained CSRF comparison. The existing sign-in composition replaces body-reader diagnostics with its fixed invalid-request response; it does not expose parser messages. No servlet parameter/query path, automatic MVC DTO binding or broad handler grant is introduced.

## Cookie delivery and commit uncertainty

`BrowserCookieWriter` is an explicit unregistered response boundary. Session delivery takes ownership of the accepted committed single-delivery grant on every exit, including precondition/header failure. It prepares no-store headers, expires the bootstrap tuple, writes the fresh session cookie and returns only internal redacted metadata. No JSON, identity DTO or CSRF presentation is serialized by this writer.

Both cookies use exactly `Secure; HttpOnly; Path=/; SameSite=Lax` with no Domain. The authenticated cookie has no persistent lifetime; bootstrap delivery accepts only a canonical fresh server-generated credential with a remaining lifetime in 1–300 seconds and clears the supplied buffer on every exit. A future caller must calculate that remaining lifetime from the admitted server expiry, never a body field or sliding renewal. Cleanup expires both exact name/path/host-only tuples and must follow successful persisted lifecycle revocation or reviewed compatible cleanup. Other response headers remain the established API controls.

Delivery refuses a committed response and replaces private header errors with one fixed cause-free failure. It closes pending raw custody; it cannot retract a partially sent response, revoke a committed database row or restore a consumed bootstrap. Tests preserve that distinction. Future routing must not automatically retry login/password replacement on an uncertain result; explicit discovery/fresh authentication and compatible recovery remain necessary. HTTP strings necessarily retain the usable cookie until the server/browser sends and processes them; raw headers must never enter logs, diagnostics, body DTOs or artifacts.

## Evidence and remaining integration

Unit checks cover canonical origin and raw target admission, security-header ambiguity, origin/metadata/form refusal, all operation credential shapes, framing conflicts, bounded strict bodies, Unicode, buffer cleanup, cookie attributes/expiry and private/committed-response refusal. Shared H2/real PostgreSQL composition checks admit a real request, verify maintained CSRF before the body reader, issue atomically, deliver only the exact cookie headers, refuse grant replay and preserve committed state on header/committed-response failure. Private fixture values are generated in JVM memory; assertions emit only booleans/counts/status. Test responses capture exact header arguments before Spring's mock response canonicalizes cookie attributes; they do not certify browser cookie-prefix enforcement.

Exact-source Java 21/25, PostgreSQL, coverage/analysis, dependency, consumer, Compose and four-browser execution receipts belong on the PR. Local Docker skips are not PostgreSQL evidence. No real mailbox, provider or installation is contacted.

Next under #370: share fresh password/session policy across typed owner mutations; integrate all authenticated/public callers and verification/restore bindings; then register complete default-disabled operator selection, request/handler/CORS/rate admission, bootstrap/discovery/logout/password lifecycle and bounded maintenance together with exact negative/compatibility evidence. Follow with Web/cross-tab serialization, isolated HTTPS secure-cookie enforcement, delayed/lost responses and switch/restart/restore/rollback evidence. Preserve schema/quota history, keys, envelopes and the accepted provenance-aware rollback constraints. This component-only change needs no migration; removing its unregistered callers/types does not undo already accepted foundations.

H1/T01/T02/M1, #328/#338 and manual, real-email and actual ingress/recovery acceptance remain open. No cookie mode, deployment, external provider, action-code/OIDC capability, publication or release is enabled.
