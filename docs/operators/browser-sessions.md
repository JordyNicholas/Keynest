# Browser cookie sessions (the default where Manager Web and the API share one origin)

**Status:** the default for a same-origin installation since D20 (T02). These are slices 1 to 8c of [#413](https://github.com/JordyNicholas/Keynest/issues/413), implementing the accepted [cookie runtime contract](../design/browser-transport/COOKIE_RUNTIME_CONTRACT.md) as [amended by D20](../design/browser-transport/COOKIE_RUNTIME_CONTRACT.md#amendment-d20-same-origin-default). An [isolated HTTPS fixture](#https-browser-fixture-ci) checks it in CI in Chrome and Firefox, and the [switch and rollback procedure](#switch-and-rollback-single-instance) below passed on a private real-HTTPS test deployment on December 9, 2026 in Chrome and Edge, and on December 20 in Firefox (#278). Safari is checked in CI only (ADR-0033 §3), and cookie sessions are not verified with [more than one API instance](multi-instance.md). Bearer sign-in is unchanged either way.

What is on by default:
- **The API** turns browser sessions on when `KEYNEST_BROWSER_ORIGIN` is set, because `KEYNEST_BROWSER_SESSION_ENABLED` defaults to `auto`. Without an origin they stay off, exactly as before. The API can't work out its own external origin, so the origin is the one setting an operator gives.
- **A Manager Web build** made with the same-origin API path (the default `/api/v1`, or a prefixed path) selects browser cookies unless `KEYNEST_SESSION_TRANSPORT=bearer` is set. A build with an absolute `KEYNEST_API_BASE_URL` (a separate API origin) keeps bearer sessions, because the cookies never cross origins.

**Upgrading a same-origin installation:** a new same-origin Web build expects the API to have `KEYNEST_BROWSER_ORIGIN` set. Either set it on the API first, as in [Switch on](#switch-and-rollback-single-instance), or build the Web with `KEYNEST_SESSION_TRANSPORT=bearer` to keep bearer sessions. A browser-cookie build against an API without browser sessions refuses sign-in and says what to set; it never falls back to bearer. An API with the origin set and no flag (for example after a rollback that relied on the old `false` default) turns browser sessions fully on after the upgrade, so set `KEYNEST_BROWSER_SESSION_ENABLED=false` explicitly to keep it off. A same-origin installation without HTTPS keeps the bearer build, because the origin must be HTTPS. Account creation and activation links work in both kinds of build ([how](#manager-web-in-browser-session-mode)).

## Settings

| Variable | Property | Default | Meaning |
| --- | --- | --- | --- |
| `KEYNEST_BROWSER_SESSION_ENABLED` | `keynest.browser-session.enabled` | `auto` (must be exactly `auto`, `true` or `false`; any other value, including an empty one, fails startup) | Registers the browser lifecycle routes below. `auto` means `true` when `KEYNEST_BROWSER_ORIGIN` is set and `false` when it isn't. While it is `false`, those paths do not exist and behave like any unknown route (they stay in the edge rate-limited set, so a flood can still get `429`). An explicit `true` or `false` wins over the origin. Both Compose files turn an unset or empty variable into `auto`; the API itself refuses an empty value. |
| `KEYNEST_BROWSER_ORIGIN` | `keynest.browser-session.origin` | empty | The single external origin of Manager Web, for example `https://keynest.example`. With the flag at `auto`, setting it turns browser sessions on. Kept while the flag is explicitly `false`, it serves only the [clear route](#clearing-browser-cookies-and-rollback). |
| `KEYNEST_BROWSER_SESSION_IDLE_TIMEOUT` | `keynest.browser-session.idle-timeout` | `30m` | A browser session ends after this long without an owner request ([ADR-0033](../architecture/decisions/ADR-0033-open-security-risks.md) §2). From 5 minutes to 8 hours (`5m` to `8h`); anything else stops the start. Session discovery and bootstrap do not count as owner requests. |
| `KEYNEST_BROWSER_SESSION_LIFETIME` | `keynest.browser-session.lifetime` | `12h` | And after this long in all, however active. From 1 hour to 7 days, never shorter than the idle timeout. Bearer sessions for scripts keep their seven days. |
| `KEYNEST_BROWSER_REVEAL_BUDGET` | `keynest.browser-session.reveal-budget` | `10` | Passwords one browser session may reveal in any five minutes before the next reveal answers `403` `reveal_unlock_required` and the owner enters the account password again at [`/browser/unlock`](#routes-only-when-enabled). `0` turns it off; at most `100`. Bearer clients are not counted. |
| `KEYNEST_BROWSER_SESSION_MAINTENANCE_DELAY` | `keynest.browser-session.maintenance-delay` | `PT30S` | Delay between [maintenance](#maintenance) batches: an ISO-8601 duration from `PT1S` to `PT1H` (a bare number is refused at startup). |

The origin rules apply when the flag is enabled or an origin is configured; if any is broken, the API refuses to start:
- the scheme is `https`;
- the host is lower case;
- a port is given only when it isn't 443;
- there is no path, trailing slash, user information, query, fragment or trailing dot in the host.

Request `Host`, `Origin` and forwarding headers never select the mode or the origin.

The browser routes have their own CORS entry, registered ahead of the general `/api/**` allow-list:
- When enabled, it accepts only the configured origin, without credentials. A same-origin call still works behind a TLS-terminating proxy, where the API sees `http` while the browser sends its `https` Origin.
- Every other origin, including those in `KEYNEST_CORS_ALLOWED_ORIGINS`, gets no grant on `/api/v1/browser/**`. When disabled, no origin gets one, except that `/api/v1/browser/clear` accepts the configured origin in [rollback mode](#clearing-browser-cookies-and-rollback).
- Behind a TLS-terminating proxy the API sees every same-origin request as cross-origin. Vault and password-tool calls with a browser session are then CORS requests to `/api/v1/vault/**` and `/api/v1/tools/**`, so also list the Web origin in `KEYNEST_CORS_ALLOWED_ORIGINS` (the fixture does).

The [HTTPS fixture](#https-browser-fixture-ci) checks one TLS-terminating topology end to end; verify your own ingress with it in mind.

## Routes (only when enabled)

Every request first passes the accepted admission:
- exact path and method;
- no query string;
- `Origin` equal to the configured origin (required on POST);
- same-origin Fetch Metadata when present;
- `X-Keynest-Browser: 1` on bootstrap;
- JSON framing;
- strict cookie parsing: duplicate or malformed recognized cookies, or a bearer `Authorization` header, get `400`.

Only after admission do CSRF comparison, the bounded body reader and the use case run. Every response is `no-store`. No response body ever contains a cookie credential.

| Method | Path | Behaviour |
| --- | --- | --- |
| POST | `/api/v1/browser/bootstrap` | Empty JSON body. Results depend on what the browser sends: <ul><li>**No credential:** allocates a five-minute `__Host-keynest-bootstrap` cookie, subject to the shared bootstrap quotas (`429` with `Retry-After`; capacity `503`), and returns `{"authenticated":false,"csrf":…}`.</li><li>**An eligible bootstrap cookie:** returns a fresh masked CSRF value without new state.</li><li>**A live session cookie:** returns its identity and CSRF value.</li><li>**A stale session cookie:** `401`, with both cookie tuples expired.</li></ul> |
| POST | `/api/v1/browser/login` | Needs the bootstrap cookie and its `X-Keynest-CSRF` header. Uses the same sign-in throttling (`429` with `Retry-After`) and password admission as `/auth/login`. It consumes the bootstrap, issues `__Host-keynest-session` and returns identity, expiry and a masked CSRF value. For an account with two-step sign-in on (ADR-0029), a correct password instead returns `200` with `{"secondFactorRequired":true,"challenge":…,"expiresAt":…}`, issues no session and keeps the bootstrap for the code step, renewing it (row and cookie) for the challenge's five minutes however early it was issued. Results: <ul><li>wrong credentials: `401`;</li><li>a live session already present: `409`.</li></ul> |
| POST | `/api/v1/browser/login/second-factor` | The code step of a sign-in with two-step sign-in on (ADR-0029). Needs the same bootstrap cookie and its `X-Keynest-CSRF` header, and `{"challenge":…,"code":…}` or `{"challenge":…,"recoveryCode":…}`. A correct code consumes the bootstrap and the challenge, issues `__Host-keynest-session` and returns identity, expiry and a masked CSRF value, as `/browser/login` does. The challenge lasts five minutes and takes five codes, and every wrong code also counts in the account's sign-in budget. Results: <ul><li>a wrong code, or a challenge that is unknown, used up, expired, from the bearer route or older than a password change: `401`, with the bootstrap kept;</li><li>a malformed body: `400` `invalid_second_factor_request`;</li><li>no bootstrap (it lasts as long as the challenge) or no CSRF header: `401` or `403`;</li><li>a live session already present: `409`.</li></ul> |
| GET | `/api/v1/browser/session` | Needs the session cookie and its CSRF header. Returns identity and expiry; it never creates or rotates state. |
| POST | `/api/v1/browser/logout` | Needs the session cookie, its CSRF header and an empty JSON body. Revokes that session and its CSRF binding, then expires both cookies and returns `204`. |
| POST | `/api/v1/browser/logout-all` | Needs the session cookie, its CSRF header and `{"currentPassword":…}`. Proves the password for this session, then revokes **every** session of the owner (browser and bearer) under fresh owner-locked checks, expires this browser's cookies and returns `204`. A wrong password gets `403` with `{"error":"browser_password_incorrect"}`, exhausted password-hashing capacity `503` `browser_password_busy` (refused before any work, nothing changed), and a malformed body `400`. Any other `503` (`browser_unavailable`) may follow a committed sign-out; the client treats it as uncertain and recovers by discovery. CSRF and Origin refusals keep their own bodies (`browser_csrf_required`, `browser_request_forbidden`). An uncertain answer is never replayed automatically. |
| POST | `/api/v1/browser/password` | Needs the session cookie, its CSRF header and `{"currentPassword":…,"newPassword":…}`. The new password follows the same rules as `/auth/password`. Atomically replaces the hash, revokes every prior session and CSRF binding, sets a fresh `__Host-keynest-session` cookie and returns identity, expiry and a new masked CSRF value (never a bearer). A wrong current password gets `403` `browser_password_incorrect`; an invalid new password `400`; exhausted password-hashing capacity `503` `browser_password_busy` (refused before any work, nothing changed). Only that capacity refusal is reported as busy; any other `503` (`browser_unavailable`), including a failure during or after the commit, may follow a committed change and is recovered by discovery. |
| POST | `/api/v1/browser/unlock` | Needs the session cookie, its CSRF header and `{"currentPassword":…}`, plus `"code"` (a current authenticator code) or `"recoveryCode"` when two-step sign-in is on (neither otherwise). Starts the session's [reveal count](#settings) over and returns `204` (ADR-0033 §2). A wrong password gets `403` `browser_password_incorrect`; a missing or wrong code `403` `browser_code_incorrect`; a code after [five wrong ones](second-factor.md) `403` `browser_codes_closed`; a code sent without two-step sign-in, or any other field, `400`; exhausted password-hashing capacity `503` `browser_password_busy`; [too many wrong passwords](../security/controls/login-throttling.md#passwords-given-again-in-a-browser-session) in this session `429` `browser_rate_limited` with `Retry-After`. Nothing else changes. |
| POST | `/api/v1/browser/clear` | Empty JSON body and `X-Keynest-Browser: 1`; no CSRF value. Revokes a presented bootstrap, expires both cookie tuples and returns `204`, without allocating state or granting identity. A live session gets `409`: it must use logout. A database failure gets `503`. |

Refusal codes:
- `401`: the session is missing or expired.
- `403`: CSRF, Origin or browser-marker refusal.
- `404`: an unknown browser route.

Cookies use `Secure; HttpOnly; Path=/; SameSite=Lax` with no `Domain`. The session cookie has no persistent lifetime. On the server a session ends after 30 minutes without an owner request and after 12 hours in all, whichever comes first ([settings](#settings)): each owner request through the cookie moves the expiry to 30 minutes from then, never past the 12 hours, and writes at most once a minute. The session's CSRF value always ends with the session. The expiry in an identity response is the one at that moment.

## Vault items with a browser session

When enabled, these owner routes also accept the session cookie instead of `Authorization`:

| Method | Path | Since |
| --- | --- | --- |
| GET | `/api/v1/vault/items` | slice 3 |
| GET | `/api/v1/vault/items/{id}` | slice 3 |
| POST | `/api/v1/vault/items/{id}/reveal` | slice 3 |
| GET | `/api/v1/vault/overview` | slice 3 |
| POST | `/api/v1/vault/items/search` | slice 3 |
| POST | `/api/v1/vault/items` (create) | slice 6 |
| PUT | `/api/v1/vault/items/{id}` (edit and rotate) | slice 6 |
| DELETE | `/api/v1/vault/items/{id}` | slice 6 |
| POST | `/api/v1/vault/exports/preview` and `/download` | slice 7 |
| POST | `/api/v1/vault/restores/preview` and `/apply` | slice 7 |
| GET, PUT | `/api/v1/account/password-policy` | slice 8a |
| POST | `/api/v1/ai/policy/explain` | slice 8a |
| POST | `/api/v1/account/email-verification/request` and `/confirm` | slice 8b |
| GET | `/api/v1/account/activity` | ADR-0033 |

Each use, reads included, needs the session cookie and its `X-Keynest-CSRF` header. It must also come from the configured origin: `Origin` is required on every method other than `GET` and `HEAD` (`POST`, `PUT`, `DELETE`) and, when present, must match on `GET`; when the browser sends Fetch Metadata it must describe a same-origin `fetch` (`Sec-Fetch-Site: same-origin`, mode `cors` or `same-origin`, destination `empty`, no `Sec-Fetch-User`). Central authentication resolves the session fresh on every request, so sign-out, `logout-all`, password change and expiry take effect on the next request. Results:
- a missing or foreign `Origin`, or cross-site Fetch Metadata: `403`, before the session is looked up;
- no CSRF header, or a CSRF value from another session or from the old bootstrap: `403`, before any handler runs;
- the session or CSRF store unavailable: `503`;
- a missing, expired or revoked session, or a bootstrap cookie: `401`;
- an item of another owner: `404`, as with a bearer.

Ownership and responses are the same as with a bearer; reveal stays `no-store`. A browser session may reveal 10 passwords in any five minutes ([setting](#settings)); the next reveal gets `403` `{"error":"reveal_unlock_required"}` until the owner proves the password at `/api/v1/browser/unlock`, and a counting store that cannot answer gets `503` `{"error":"reveal_unavailable"}`, never an uncounted reveal. Each session has its own count, which is removed with the session. The unlock route has the client and route rate limits and password-hashing admission, but no per-account budget of wrong codes yet, like the second-factor account routes (follow-up in ADR-0033). After an operator lowers the idle or total limit, each existing session is cut to the new limit at its next owner request, which itself still succeeds. A reveal of an item that turns out to be missing still counts, and a session that ends between its sign-in check and the count gets the same `403`; neither opens anything. Bearer requests to these routes behave exactly as before.

### Export and restore

With a browser session, export and restore use the typed browser paths. Request bodies, limits, response codes and the `.keynest` file are the same as with a bearer:
- **Export download** proves the account password for the acting session. The session and the credential are checked again, fresh, before the file is encrypted and again right before it is written. Once bytes are being sent they cannot be recalled.
- **Restore preview** binds its plan to the exact session that previewed it and to the credential read fresh for it. The same owner's other sessions, a bearer or another owner get `409` (`RESTORE_PLAN_INVALID`).
- **Restore apply** proves the account password for that session. Inside the writing transaction it checks again that the session is live and the credential unchanged. A session signed out, expired or revoked after the preview gets `401`. A password change signs out the owner's other sessions, so a plan previewed in one of them cannot be applied (`401`); the plan's credential binding is a second check. If the credential changes while the session stays live, apply answers `401 RESTORE_SESSION_REQUIRED` (a bearer gets `403 RESTORE_REAUTH_FAILED` in that case).

### Owner email verification

With a browser session, `POST /account/email-verification/request` and `/confirm` use the typed browser path:
- the request proves the current password, and the mailed proof is bound to the exact browser session that asked for it;
- confirm succeeds only with that same session (every tab of the browser shares it) and its CSRF value; the same owner's other sessions, a bearer or another owner get `400 VERIFICATION_LINK_INVALID`, and a signed-out session gets `401`;
- confirmation marks the mailbox verified and does not change the password, the sessions or the Vault.

The Web opens a verification link in any tab of the signed-in browser. Account activation links, for new accounts, need no session at all; see [Manager Web in browser-session mode](#manager-web-in-browser-session-mode).

### Password tools

`GET /api/v1/tools/policy`, `POST /api/v1/tools/validate` and `POST /api/v1/tools/generate` select the account's password policy when an owner is known, and the built-in policy otherwise. With browser sessions enabled they also take the owner from the session cookie, but only when the request carries `X-Keynest-CSRF`:
- with the CSRF header, the same Origin, Fetch Metadata and CSRF checks apply as above, and a wrong value gets `403` instead of a silent fallback to the built-in policy;
- with a missing, expired or revoked session, or without the CSRF header, the request stays anonymous, exactly as before;
- a bearer still selects the policy as before, and the seal, open and hash demo tools never read the cookie.

## Manager Web in browser-session mode

A Manager Web build made for the same-origin API path uses browser sessions by default (D20):

```sh
npm run build                                    # same origin: browser cookies
# Rollback, CI or local testing only (ADR-0033 §1):
KEYNEST_SESSION_TRANSPORT=bearer KEYNEST_BEARER_BUILD=script-readable-session npm run build
```

- Since [ADR-0033](../architecture/decisions/ADR-0033-open-security-risks.md) §1, a **production** build that would keep the bearer (an absolute `KEYNEST_API_BASE_URL`, or `KEYNEST_SESSION_TRANSPORT=bearer`) fails unless `KEYNEST_BEARER_BUILD=script-readable-session` acknowledges that its pages keep the session where scripts can read it. Such a build prints a warning, and its pages show a note once signed in. Use it only for the [rollback](#switch-and-rollback-single-instance), CI fixtures or local testing against a loopback API; deploy Manager Web and the API on one address instead. Development builds (`ng serve`) are not checked.

- `KEYNEST_SESSION_TRANSPORT` accepts `bearer` or `browser-cookie`. Unset or empty, it follows the API destination: `browser-cookie` for a same-origin path (the default `/api/v1` or a prefixed path such as `/keynest/api/v1`), `bearer` for an absolute `KEYNEST_API_BASE_URL`. Any other value fails the build.
- An explicit `browser-cookie` with an absolute `KEYNEST_API_BASE_URL` fails the build, because the `__Host-` cookies and Origin checks never cross origins.
- Serve the Web and the API from the origin set in `KEYNEST_BROWSER_ORIGIN` on the API (with the flag left at `auto`, or `true`). A bearer build keeps working against an API that has browser sessions enabled.
- If the API has browser sessions off (no origin set, or the flag `false`), it answers the bootstrap like any unknown route, without a `browser_*` error code. A browser-session build then refuses sign-in with "Keynest could not start a browser sign-in here. Open Keynest at its usual address." and names both settings (the same answer can come from opening an enabled installation at another address behind a TLS-terminating proxy). It never falls back to a bearer, and the password is never sent. Before rebuilding with bearer, check the API's startup log: an API with browser sessions off logs `Browser sessions are disabled: revoked …` at every start; if it doesn't, the cause is the address or an intermediary, and a bearer build would only weaken T02.

What the browser-session build does:
- On first load it removes any bearer an earlier build left in `sessionStorage` or `localStorage`, and it never stores a credential. The session cookie is HttpOnly; the tab keeps the email and the masked CSRF value in memory only.
- Opening a workspace page asks `POST /browser/bootstrap` whether this browser already has a session. The public home page does not, so an anonymous visit allocates no browser state.
- With two-step sign-in on, the sign-in dialog asks for a code from the authenticator app, or a recovery code, after the password. The code step uses the bootstrap from the password step, so signing in from another tab while it waits uses up that bootstrap and ends the step; the dialog then says so and asks for the password again. Five wrong codes, or five minutes, also send the owner back to the password.
- Sign-in, discovery and sign-out hold one exclusive [Web Lock](https://developer.mozilla.org/docs/Web/API/Web_Locks_API), so tabs never interleave them. A browser without Web Locks cannot sign in and is told why.
- After sign-in or a confirmed sign-out, the tab posts a fixed `signed-in` or `signed-out` notice on a `BroadcastChannel`. Other signed-in tabs then ask the server again under the lock and keep or drop the session accordingly; the notice carries no identity or CSRF value.
- A sign-in that gets no answer is reported as unknown, the tab's state is dropped, and nothing is retried automatically; reloading the page reconciles. If a session cookie was revoked elsewhere, sign-in renews the bootstrap once.
- Sign-out clears the tab only when the API confirms it (`204`, or `401` when the session is already gone). Otherwise the HttpOnly cookie may still be live, so the tab stays signed in and says "Sign-out could not be confirmed, so this browser may still be signed in. Choose Sign out again." It is not retried automatically. After a `403` (a stale CSRF value), the tab refreshes its presentation so the next explicit sign-out can work.

Account creation and activation links use two public routes, `POST /api/v1/auth/registrations/request` and `/activate`. The API refuses a Keynest browser cookie on them like on every `/api/v1/auth` route, and a browser often holds one: opening an activation link checks for a session first, which sets the five-minute bootstrap cookie. So the Web tells the browser to send those two requests without credentials (`credentials: 'omit'`). Neither reads, starts or changes a session, and ordinary sign-in follows activation. In a browser that is signed in to another account, the page says to sign out first. Without credentials, the browser also leaves out the cookies, Basic authentication and client certificates of an access proxy in front of Keynest: if you run one, sign-up gets that proxy's refusal unless it lets these two routes through.

Adding, editing, rotating and deleting Vault items (slice 6), export and restore (slice 7), the account password policy and AI explanations (slice 8a), owner email verification (slice 8b), and password change and signing out all devices (slice 8c, through the browser routes above) work with the session, and the password tools use the account's policy. Password change and signing out all devices run under the same cross-tab lifecycle lock as sign-in and sign-out; after a password change the tab adopts the fresh session and other tabs reconcile, and after signing out everywhere every tab returns to the home page.

First-owner setup still works: after the owner is created, the page signs in through the browser session. `/api/v1/auth` routes refuse browser cookies, so setup cannot run while the browser holds one. A five-minute bootstrap cookie is set by a sign-in attempt, by opening a workspace page while signed out, and by other tabs checking the server after a sign-out. The setup page then offers **Clear Keynest sign-in cookies**, which calls the clear route; if the browser is signed in, it says to sign out instead.

## What these slices do not do

- **Other routes:** cookie authority is not accepted anywhere else. When enabled, an ambiguous credential on another `/api/v1` route gets a fixed `400`, before authentication or any handler. Ambiguous means:
  - a duplicate or malformed recognized cookie;
  - a recognized cookie together with an `Authorization` header;
  - a recognized cookie on any `/api/v1/auth` route, matched as routing matches it (decoded, path parameters ignored), so bearer sign-in, setup, signup and session routes never see browser credentials.

  A request from a browser page that carries a bearer (`Authorization`) or asks for one (`/api/v1/auth/login` and its second-factor step) gets `403` `{"error":"bearer_from_browser"}` (ADR-0033 §1). A browser page is one whose request carries `Origin` or `Sec-Fetch-Site`, which every current browser adds to a script's request on an HTTPS or localhost page, and a script cannot remove (a same-origin `GET` may carry only `Sec-Fetch-Site`). Other Fetch Metadata headers alone don't count, because Node's built-in `fetch` sends `Sec-Fetch-Mode`. A proxy that strips both turns this refusal off, so pass them through to the API. Scripts, `curl` and other non-browser clients send neither, so their bearer requests behave exactly as before. Anonymous `/api/v1/auth` routes a page uses (signup and its activation, first-owner setup) are not affected. A lone browser cookie on any other authenticated route is no credential, so it gets `401`. The bearer `/api/v1/auth/password` and `/auth/logout-all` keep refusing the cookie with `400` as above; the browser equivalents are the `/api/v1/browser` routes.
- **Web client:** a same-origin build uses browser sessions unless it is made with `KEYNEST_SESSION_TRANSPORT=bearer`, and it offers every owner operation and account creation. A production build for a separate API origin, or an explicit bearer build, needs `KEYNEST_BEARER_BUILD=script-readable-session` and works only while the API has browser sessions off (ADR-0033 §1).
- **Real-deployment evidence:** on December 9, 2026 the [switch and rollback procedure](#switch-and-rollback-single-instance) passed on a private real-HTTPS [test deployment](test-deployment.md), with one API instance, in Chrome and Edge on Windows ([#278 evidence](https://github.com/JordyNicholas/Keynest/issues/278#issuecomment-7540772315)). The CI fixture also runs in Firefox (D20), and on December 20, 2026 the owner ran the same walkthrough, with the rollback check, in Firefox on Windows, and it passed ([#278](https://github.com/JordyNicholas/Keynest/issues/278#issuecomment-7891249452)). Both runs came before the ADR-0033 session limits. Safari is checked in CI (ADR-0033 §3), not by hand on a deployment. More than one API instance is supported with the keyring off (ADR-0027), but cookie sessions are [not verified there](multi-instance.md), and the switch procedure stays single-instance.

## Maintenance

A scheduled task deletes expired browser state in bounded batches: bootstraps, CSRF bindings whose session expired or is gone, admission events older than an hour and idle client keys. Each run is one transaction of at most 200 rows, every 30 seconds by default (`KEYNEST_BROWSER_SESSION_MAINTENANCE_DELAY`). It runs whether or not browser sessions are enabled, so rows left after a rollback still expire. Expiry at use time stays authoritative when maintenance is late. A failed run logs one line without detail and the next run retries.

## Clearing browser cookies and rollback

`POST /api/v1/browser/clear` lets a browser drop its Keynest cookies without signing in. It is served:
- with the flag `true`, beside the other routes;
- with the flag `false` while `KEYNEST_BROWSER_ORIGIN` is still set. In this rollback mode it is the **only** browser route: bootstrap, login, session and logout are unknown routes again, and no cookie authority exists.

With the flag `false` and no origin, nothing is registered and the API behaves exactly as before browser sessions existed.

Clearing never signs anyone out: a browser with a live session gets `409`.

**Revocation on a flag-off start (#461).** Whenever the API starts with `KEYNEST_BROWSER_SESSION_ENABLED=false`, it does the following before it accepts requests:
- it revokes every browser session; their CSRF bindings and any pending owner email-verification proofs bound to them go with them;
- it deletes every bootstrap binding;
- it logs only the counts (`Browser sessions are disabled: revoked N browser sessions and M bootstrap bindings.`).

Bearer sessions, accepted-admission quota events and client keys are kept. Turning the flag off is therefore the revocation step of a rollback. No browser session outlives it, and none authenticates again if the flag is turned back on later. A browser that still holds an old cookie gets `401` and signs in again.

## Switch and rollback (single instance)

Run one API instance against the database. An instance started with the flag off revokes every browser session, including sessions created by instances that still have it on. Never run instances with different flag values side by side, and deploy with stop-then-start, not overlapping updates.

**Prerequisites:**
- Manager Web and the API are served from one HTTPS origin, with the API at `/api/v1` on that origin, through your reverse proxy or a hosting rewrite.
- The bearer build already works there.
- You have a database backup.

**Switch on:**
1. On the API, set:
   - `KEYNEST_BROWSER_ORIGIN` to the exact Web origin, for example `https://keynest.example`;
   - `KEYNEST_BROWSER_SESSION_ENABLED` left unset (`auto`) or `true`; a value of `false` left from an earlier rollback must be removed or changed;
   - that origin in `KEYNEST_CORS_ALLOWED_ORIGINS` (needed behind a TLS-terminating proxy, see [Settings](#settings)).
2. Restart the API. It refuses to start if the origin breaks the rules above.
3. Build Manager Web with the default same-origin API path, without `KEYNEST_SESSION_TRANSPORT` (or with `browser-cookie`), then deploy it. Do steps 2 and 3 back to back: from the API restart until this deploy finishes, the bearer build's pages are refused (`403 bearer_from_browser`, ADR-0033 §1), because a proxy passes the browser's `Origin` and `Fetch Metadata` through.
4. Users sign in again. The new build discards any bearer an older build stored in the browser. A page of the old bearer build still open gets `403` `bearer_from_browser` once the flag is on (ADR-0033 §1) and must be reloaded. Bearer sessions of scripts stay valid on the server until they expire or are revoked, because bearer sign-in stays supported for non-browser clients.

**Roll back.** Do steps 1 and 2 back to back, in a short maintenance window:
1. On the API, set `KEYNEST_BROWSER_SESSION_ENABLED=false`. Keep `KEYNEST_BROWSER_ORIGIN`, so the clear route stays available, and keep the Web origin in `KEYNEST_CORS_ALLOWED_ORIGINS`, which a bearer build behind a TLS-terminating proxy needs too. Restart. The startup log reports how many browser sessions were revoked.
2. Deploy the **bearer** Web build (`KEYNEST_SESSION_TRANSPORT=bearer` with `KEYNEST_BEARER_BUILD=script-readable-session`). Between steps 1 and 2, the browser-session build can't sign in, because its routes are gone.

   Don't reverse the order. While the flag is on, the API answers `400` to any request that carries a Keynest cookie on a sign-in route, or a cookie together with a bearer. A browser still holding a cookie therefore can't sign in with the bearer build until the flag is off.
3. Users sign in with the bearer build. With the flag off, leftover Keynest cookies are ignored. Browsers can drop them through **Clear Keynest sign-in cookies** on the setup page.
4. Later, remove `KEYNEST_BROWSER_ORIGIN` to return to the exact pre-browser-session behaviour. Keep `KEYNEST_BROWSER_SESSION_ENABLED=false` while the origin is set: with the flag at `auto`, the origin alone turns browser sessions back on. Keep building the Web with `KEYNEST_SESSION_TRANSPORT=bearer`, because a same-origin build otherwise selects browser cookies again.

**Check the rollback.** To prove that rollback revoked the old sessions:
1. Keep one browser signed in with the cookie build.
2. Roll back, without clearing that browser's cookies in step 3.
3. Switch on again, including redeploying the browser-session Web build.
4. Reload that browser without signing in. Its old cookie must be refused (the server answers `401` and expires it), and the page must ask for sign-in.

## HTTPS browser fixture (CI)

The Packaged Compose smoke job runs `apps/manager-web/scripts/verify-browser-session.mjs` against a disposable API. The API is started with `scripts/fixtures/compose.browser-session.yml`, which leaves the flag at `auto` (D20), sets the origin `https://localhost:8443`, that origin in the CORS allow-list and a two-second maintenance delay, so the origin alone turns browser sessions on. A local TLS front with a throw-away certificate serves the default same-origin Web build (no `KEYNEST_SESSION_TRANSPORT`, so browser cookies) and forwards `/api/v1` to the API. Headless Chrome, and then headless Firefox with Puppeteer's automation profile on a fresh account (D20), each check (the owner's manual Firefox walkthrough is tracked separately on #278):

- the public home page sets no cookie;
- sign-in through the Web sets exactly one `__Host-keynest-session` cookie: `Secure`, `HttpOnly`, `SameSite=Lax`, `Path=/`, host-only, no `Max-Age`; the bootstrap cookie is consumed; scripts cannot read either;
- lifecycle and reveal responses are `no-store`; no cookie value issued during the run appears in any API body returned through the front, and no cookie or CSRF value is in either tab's browser storage after both sign-ins;
- the page reads and saves the account password policy with the session;
- the Web changes the password with two tabs signed in (both stay signed in on the fresh session; the old password and every prior bearer stop working), then signs out all devices (both tabs return home, the cookie is expired and bearers are revoked);
- the Web adds an item, renames it and deletes it, then exports the Vault and restores that file from the page (a wrong account password on apply gets `403`); each result is checked with a bearer, and every Vault request from the Web, writes included, carries the CSRF header and no `Authorization`;
- hostile, `null`, sibling-port and `http` Origins get `403` on reveal, logout and item create (mostly from CORS); an Origin that passes the general CORS allow-list is refused on reveal by Keynest's own browser Origin check; form content types get `415`; a real cross-site form POST reaches the front without the session cookie (`SameSite=Lax`), and the session stays live;
- `/browser/clear` with a live session gets `409` and keeps the session; after sign-out it returns `204` and leaves no Keynest cookie;
- signing out in one tab returns the other tab to the home page, and the old cookie is refused by the server;
- with a sign-in answer held back for three seconds after the API committed it, a second tab opened while it is held sends no discovery until that answer is delivered, then adopts the newer session;
- two-step sign-in (ADR-0029): the Account page turns it on over the session (password, the QR code and key, a code from the key, the ten recovery codes); the next sign-in answers the password with a challenge and no session while the bootstrap stays; a wrong code gets `401` and no session; the right code issues one session cookie and consumes the bootstrap and the challenge; a recovery code signs in once; the key and the recovery codes are never in browser storage or the API log;
- an AI agent's whole connection (ADR-0044): the owner signs in on the approval page, approves with the password and a code, and the agent exchanges its one-time code, asks its three questions and gets nothing of the account in any answer; Cancel, a request that wants to return elsewhere, the page inside another site's frame, and Disconnect, after which the token is refused at once;
- 250 expired bootstrap rows are removed by maintenance in batches of at most 200;
- the API log contains no cookie, CSRF, bearer or Vault secret value from the run.

The bearer browser paths (same-origin and split-origin, with and without reduced motion) then run again with the mode on. Finally the API restarts with the flag `false` and the origin kept: the fixture checks that only `/clear` is served (it expires both cookies; without an Origin the other browser routes answer exactly like an unknown route, and with the browser Origin they get no lifecycle answer; a foreign Origin gets `403`), and the bearer paths run a third time.

The fixture does not prove a real ingress, a real certificate, other browsers, or the switch and rollback procedure for a real installation.

