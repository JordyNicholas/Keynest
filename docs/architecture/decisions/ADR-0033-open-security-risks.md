# ADR 0033 — Closing the open security risks: the browser credential (T02) first, then the rest of the register

## Status

**Accepted** — December 20, 2026 (America/Sao_Paulo), #562, owner decision D30 ([roadmap §7](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions)). Proposed the same day. Roadmap M1 closeout (T02, [roadmap §4A](../../contributing/project/roadmap.md#m1--hardening)) and the 1.0 definition of "solid" ("every High and Medium threat-model item is fixed or explicitly accepted in an ADR"). Asked whether to accept T02's remaining risks to close milestone 1, the owner answered on December 20: "I believe we must address these topics and any other risks related to security." This ADR answers that: §1 to §4 address T02, §5 gives a plan for every other open or accepted-with-gaps risk in the [threat model](../../security/threat-model.md#threat-register), and §7 asks the owner four questions. Security updates and new features each need the owner's yes before merging (D17).

**Owner decision, December 20, 2026 (D30).** Asked whether to accept this ADR with the maintainer's four suggestions in §7, the owner answered: "Accept ADR-0033". So:
1. Production builds of Manager Web use only the cookie session; setups with Manager Web and the API on separate addresses move behind one address.
2. Browser sessions end after 30 idle minutes and 12 hours in all, and 10 reveals in 5 minutes ask for the password again, as operator-changeable defaults within the stated bounds.
3. Real Safari on a GitHub Mac runner counts as the Safari check for M1; a hand walkthrough in Safari stays recorded as untested.
4. The §5 plan stands: the listed fixes are built after T02, the next ADRs are passkeys, metadata sealing, recently deleted and the zero-knowledge study, and T09/T13 (application part), T18 and T19 are accepted as stated.

**T02 build, December 20, 2026.** Step 1 (API) merged as #563, step 2 (Manager Web) as #564, the Angular 22 move that cleared #381 as #565 (D31), step 3 (Safari in CI) as #566, each on the owner's yes, and step 4 (docs, with a test fix) as a reviewed docs and bugfix change (D17). T02 now reads Medium with the residual in §4.

**Owner decision, December 21, 2026 (D32).** Asked whether T02's remaining risk is acceptable, so that milestone 1 and #278 can close, the owner answered: "Accept and close M1". T02 is **Medium, residual accepted**; M1 is closed and #278 is closed. The §5 build items follow in the §6 order, each security update still needing his yes.

## Context

### What is left of T02

T02 (bearer theft through XSS or a malicious dependency) is **High, open**. The controls built so far (tab-scoped storage, CSP and headers, the HttpOnly browser session with CSRF on every owner route, the same-origin default since D20, the Firefox fixture and the owner's Chrome, Edge and Firefox walkthroughs on a real HTTPS ingress) leave three things:

1. **A script-readable sign-in token** still exists where Manager Web and the API sit on separate addresses (a build with an absolute `KEYNEST_API_BASE_URL`), in an explicit bearer build (`KEYNEST_SESSION_TRANSPORT=bearer`, which the test deployment on Vercel still sets), and on a same-origin installation without HTTPS. A script in the page can read it and use it from anywhere for up to seven days.
2. **An injected script can act as the owner while the page is open**, even with cookies: it can call every route the page can, reveal every password one by one, and, with the account password it reads from the sign-in form, also call the bearer route `/auth/login` and carry a bearer away, because that route stays open when browser sessions are on.
3. **Safari is untested.** The owner has no Mac or iPhone; D20 records Safari as untested and does not block M1 on it.

What the current code gives:

| Fact | Where |
| --- | --- |
| Sessions, bearer or cookie, last seven days with no idle limit | [browser sessions](../../operators/browser-sessions.md), ADR-0007 |
| Reveal needs only a live session; export, batch delete, logout-all and password change already need the account password | [API index](../../api/README.md), ADR-0013, #468, ADR-0018 |
| The production CSP is `script-src 'self'` with no inline script or eval, `style-src 'self' 'unsafe-inline'`, and no Trusted Types | `apps/manager-web/scripts/web-security.mjs` |
| The HTTPS browser-session fixture runs Chrome and Firefox through Puppeteer | `apps/manager-web/scripts/verify-browser-session.mjs` |
| The repository is public, so GitHub's macOS runners, artifact attestations and SBOM uploads cost nothing | GitHub settings |

### Why "accept" was not the answer

D16 (c): "We must avoid accepting known limitations if we can work on them." Most of T02 can be worked on. The part that cannot (a script running inside an open, unlocked page can do what the page does) is the same for every web application; the work here makes it smaller, shorter and visible, and the owner then decides whether what is left is acceptable.

## Decision

### 1. No script-readable sign-in token in any production build of Manager Web

**Chosen: option A.**

| Option | What it does | Why not, or why |
| --- | --- | --- |
| **A. Cookies only** | A production build of Manager Web always uses the HttpOnly browser session. A build with an absolute API address, or with `KEYNEST_SESSION_TRANSPORT=bearer`, fails with a message that points to the same-origin proxy (the Caddy template and the Vercel rewrites already in the repository). Development builds (`ng serve` against `http://localhost:8080`) keep the bearer, and say so on screen. | Removes the token instead of guarding it. No new cryptography. Every supported deployment already has a one-address path. |
| B. Keep the bearer but bind it to the browser (DPoP, RFC 9449, with a non-extractable WebCrypto key) | A stolen bearer is useless away from the browser that holds the key. | A second transport to keep correct, signature checks and a replay cache on every request, and a new public-key use that D11 would require to offer a post-quantum option browsers do not have yet. It gives about what A gives, with far more code. |
| C. Keep the bearer in memory only and shorten it | The token no longer survives in `sessionStorage`. | A script still reads it from memory. Not enough on its own. |

With A, the API side closes the second way out:

- **The bearer routes refuse requests that come from a browser page while browser sessions are on.** `/auth/login`, its second-factor step and every route that takes `Authorization: Bearer` answer `403 bearer_from_browser` when the request carries `Origin` or `Sec-Fetch-Site` (narrowed from any `Sec-Fetch-*` header in the Safari step, because Node's built-in `fetch` sends `Sec-Fetch-Mode`). Every current browser sends these on a script's `fetch` and a page cannot remove them; scripts, `curl` and the future CLI (ADR-0020 amendment, D4) do not send them. So an injected script that reads the password can no longer turn it into a token it carries away.
- **Same-origin without HTTPS is not a supported production setup.** The API already refuses a browser origin that is not HTTPS. Manager Web served over plain HTTP from anything but `localhost` cannot keep a `Secure` cookie, so it shows "This page must be served over HTTPS" and signs no one in.

*Build note (step 2, approved with #564):* a production build that would keep the bearer is refused unless `KEYNEST_BEARER_BUILD=script-readable-session` acknowledges it. The acknowledgement exists for rollback to a bearer setup, CI and local testing, and pages built with it say that their session can be read by scripts. The owner approved this when he said "Merge #564" on December 20, 2026.

### 2. Make an open page worth less to an injected script

None of these stop a script that is already running; together they make it harder to inject one, shorten the time it has, cap what it can take, and stop it carrying a session away.

1. **Trusted Types in the production CSP.** Add `require-trusted-types-for 'script'; trusted-types angular angular#bundler` to the generated policy, and build with Angular's Trusted Types support. Writing HTML or script URLs into the page through an unsafe browser API then throws instead of running. Browsers without support ignore the directive, so nothing breaks there. The node and browser fixtures check that the policy is emitted and that the app works under it.
2. **Shorter sessions.** Browser sessions end after **30 minutes without a request from the owner** (the page's own background checks do not count) and after **12 hours** in all, whichever comes first. Bearer sessions for non-browser clients keep the seven days. Both limits are operator settings with those defaults and bounds (idle 5 minutes to 8 hours, total 1 hour to 7 days).
3. **A reveal budget with a password step.** Each browser session may reveal **10 passwords in any 5 minutes**. The next reveal answers `403 reveal_unlock_required`, and Manager Web asks for the account password (and the two-step code when it is on) through a new `/browser/unlock` route with the same throttling as sign-in. A correct answer resets the budget for that session. Export and batch delete keep their own password steps; the health report reveals no password and is not counted. The budget is per session, held in the database like the other shared limits (ADR-0027), and an operator setting (1 to 100, or off).
   *Build note (December 31, 2026):* until then `/browser/unlock` had only the per-client request limit. Wrong passwords now have the sign-in limits, in a budget of their own per session that all its password steps share, so the guessing can't move on to the next step. Failed sign-ins from outside can't use it up, it never slows down signing in, and it doesn't reach the owner's other sessions, so a stolen session can't stop **Sign out all devices**. The comparison of a new backup passphrase with the account password keeps its own limit per owner (T27). The bearer routes for scripts keep the per-client limit only.
4. **A visible record.** Each reveal already writes a fixed security event. Manager Web adds "Recent activity on this account" (time, action, how many reveals) from the owner's own events, so an owner can see reveals they did not make.

What stays, said plainly: while the page is open and unlocked, an injected script can do what the owner can do, up to 10 reveals before it needs the password, and for at most 30 idle minutes.

### 3. Safari: test it in real Safari on a GitHub Mac runner

**Chosen: real Safari** on a `macos-latest` GitHub runner, free for a public repository. The browser-session fixture gets a Safari mode that drives Safari through `safaridriver`, the WebDriver server that ships with macOS, using the same steps it runs in Chrome and Firefox: cookie attributes, CSRF and Origin refusals, sign-in, add, rename and delete an item, reveal, the new reveal budget and unlock, idle expiry with a shortened test setting, sign-out across tabs, rollback mode. Puppeteer does not drive Safari, so this mode uses `selenium-webdriver` as a development dependency of the fixture only. Playwright's WebKit on Linux was considered and rejected as the evidence: it shares Safari's engine but not Safari's own cookie and tracking rules, which are what this test is about.

*Build note (step 3):* the Safari check is its own script, `verify-safari-session.mjs`, using plain W3C WebDriver calls to `safaridriver` instead of `selenium-webdriver`, so no package is added. It runs the browser-specific steps: sign-in, the cookie as Safari stores it, reveal and the reveal prompt, adding an item, and sign-out across tabs. The refusals, the reveal budget and the idle and lifetime limits are enforced by the API whatever the browser: the refusals are also checked in the Chrome and Firefox fixture, and the budget and both limits in the API tests, which move the clock instead of waiting (the shortest idle limit an operator may set is 5 minutes, too long for a browser run). The API runs from its jar with the in-memory database, because GitHub's macOS runners have no Docker. The job pins `macos-15` rather than `macos-latest`, so a runner change is a reviewed edit. It also checks that a bearer request sent from the page is refused on Safari's own Fetch Metadata.

The job runs on pull requests that touch the session code and once a day on `main`. A human walkthrough in Safari stays untested until a Mac or iPhone is available; §7 asks whether the CI run counts as the Safari check, as the CI run counted for the first-run time in D12.

### 4. When T02 counts as addressed

After §1 to §3 are merged and green, T02's row reads: no script-readable session in any production build; the bearer routes closed to browser pages; Trusted Types; 30-minute idle and 12-hour sessions; 10 reveals per 5 minutes before a password step; Chrome, Edge, Firefox and Safari tested. Its risk becomes **Medium**, with the residual above stated. The owner then decides whether that residual is acceptable. If he says yes, M1 closes and #278 closes; if not, T02 stays open and the next step comes back to him.

### 5. The rest of the register

Each row says what is left today, what this ADR proposes, and when. "Build" items are concrete and come as their own PRs after acceptance; "next ADR" items are too large or too product-shaping to decide inside this one and get their own design for the owner's acceptance. "Accept" items are those where no application change removes what is left; each still lists what an operator does about it.

| ID | Risk today | What is left | Proposal | When |
| --- | --- | --- | --- | --- |
| T01 | Medium, open | Lockout of a target from new networks; distributed floods; the factor is phishable | Passkeys (WebAuthn) as a second factor that cannot be phished (with T25). Edge limits stay an operator task, with a reference configuration added to the [availability page](../../security/controls/availability.md) | Next ADR (passkeys) |
| T03 | Low | A stolen live bearer works until it expires | Covered by §1 and §2 for browsers; bearer clients keep seven days | With T02 |
| T05 | Medium | Upgraded installations keep v1 writes and v1 rows until an operator runs the migrations and raises the floors | **Build:** once the Seal and keyring migrations report zero rows left, the API raises the Seal, item AAD and legacy floors itself, records it in the state directory and logs it once; it never lowers them. Joint rollback of the database and the state directory together stays undetected by the server (the browser check still warns) | **Built (step 7):** the record is `vault-floors` in the state directory. The Seal and item AAD floors apply at once, also mid-run when a migration pass reports none pending; the legacy-key floor applies from the next start, as the operator's setting does. Only with the keyring on, where every write is Seal v2 under item AAD v2 with a data key; with it off the floors stay the operator's. `keynest.vault.automatic-floors=false` ignores the record for a deliberate restore of an older database |
| T06 | High, accepted MVP limitation | The server opens every item, so a compromised API process exposes the Vault | Only opening items in the browser (zero knowledge) removes this. It changes health reports, site rules, restore and AI features, so it gets a design study first, with the trade-offs, before any decision | Next ADR (design study, M3) |
| T07 | Medium, open | Labels, usernames, URLs, emails and timing are plain in the database | Seal usernames, URLs and notes under the owner's data key (the keyring makes this possible now); keep the label and kind plain for listing, or seal them too and sort in the browser. Changes the item format and restore | Next ADR (M2 Track A) |
| T08 | Medium, operational | Demo settings can reach a real host | **Build:** the HTTPS ingress checker also fails when the public address answers the development tool routes or a demo-marked keyring | **Built (step 10):** `/tools/health` now says `demoKey` (a demo-marked keyring, or the demo environment key with the keyring off) and `developmentTools` (demo seal and open answering, unless the tools are off); the checker's `API_DEMO_SETTINGS` fails when either is true, or when an older API lacks them |
| T09, T13 | Medium, open | Floods can fill the limiter table or the password-hashing slots | **Accept** the application part: shared limits are in place (ADR-0027) and no application stops a distributed flood. Add a reference edge rate-limit configuration (Caddy and nginx) to the availability page | **Built (step 13):** reference nginx and Caddy limits on the availability page; the threat model marks the application part accepted |
| T10 | Medium, open | The anonymous tools take password candidates and cost hashing work | **Build:** an operator setting `KEYNEST_PUBLIC_TOOLS=on|signed-in|off` (default `on`, so the homepage tools keep working); request sizes are already bounded. Row drops to Low | **Built (step 8):** `KEYNEST_PUBLIC_TOOLS` (`keynest.tools.public-access`) guards validate, generate, hash-password, verify-password and the demo seal and open; `signed-in` answers `401` to anyone without a bearer or a CSRF-checked browser session, `off` answers `404`. Hash-password and verify-password became optional-owner routes, with browser-cookie authority like the other policy tools, so `signed-in` works in a browser session; the demo seal and open became optional-owner routes (bearer only). Only `on`, `signed-in` and `off` are accepted. Policy and health stay public. Manager Web's tools page explains both refusals |
| T11 | High, open process control | Framework debug logs, proxies, APM or future code can leak secrets | **Build:** a canary test: integration tests store known canary values (a Vault password, the master password, a bearer, a TOTP secret, a backup passphrase), run with Spring web and security debug logging on, and fail if any canary appears in the log output, security events or error bodies. Production refuses to start with `DEBUG` or `TRACE` on Keynest, Spring Security or Spring web loggers unless an operator override is set. Row drops to Medium (proxies and APM stay operator tasks) | **Built (step 5):** the canary test found the Vault password, the authenticator key and other secrets printed by Spring's body logging at TRACE; secret-carrying request and answer objects now print no value, the body-logging loggers stay at INFO, and the startup refusal uses `KEYNEST_LOGGING_ALLOW_DEBUG` as the override |
| T12 | High, operational | Untested backups or a lost state directory lose the Vault | **Build:** the API warns at startup and in the health endpoint when no backup of the state directory has been confirmed for 30 days (the confirmation already exists for scheduled rotation). The rest is operator practice with the existing drills. | **Built (step 9):** with the keyring on, the API logs a warning at startup, and once when the warning starts while it runs (checked hourly), when no backup of the state directory has been confirmed within `KEYNEST_KEYRING_BACKUP_WARNING_AFTER` (default 30 days, 1 to 365), none ever was, or none since the active master key was made. The new health group `/actuator/health/backup` answers `{"status":"BACKUP_DUE"}` then, and `{"status":"UP"}` otherwise, both with HTTP 200; `BACKUP_DUE` ranks below UP, so the aggregate health and readiness never change because of it |
| T14 | Medium, operational | TLS, CORS and proxy setup are the operator's | Covered by §1 (one origin only) and the ingress checker; stays operational | With T02 |
| T15 | High, open release hardening | No image scan, no signed artifacts, no audit | **Build:** GitHub build-provenance attestations and a CycloneDX SBOM for every release asset (Java libraries, API image, Manager Web build, companion zip), and an image scan in CI that fails on high or critical findings with a fix. Attestations use Sigstore's classical signatures; D11 is met by recording that and the trigger to move (a post-quantum signing option in Sigstore). The independent audit stays the M3 budget decision | **Built (step 6):** every CI run scans the Manager API image with Trivy, pinned by version and checksum instead of its GitHub Action because of the March 2026 tag compromise, and fails on high or critical findings with a fix (acceptances last at most 45 days). The source-release job attests all six release assets before creating the release, and the image publication attests provenance and the image's CycloneDX SBOM in GHCR. Manager Web's build and the Java JARs are not release assets (Web deploys from source, Maven is deferred by D29), so they get attestations when they become assets; the companion zip has no third-party code, so it gets provenance only. D11: Sigstore signs with ECDSA P-256, and the trigger to move is a post-quantum or hybrid option in Sigstore's public instance and `gh attestation verify`. Row drops to Medium, with the audit still open |
| T16, T17 | Gated | Features not built | No change; they stay gated by ADR-0019 and ADR-0020 | — |
| T18 | High, custody limitation | A stolen backup file allows offline guessing of its passphrase | **Accept** with what exists (15-character minimum, bounded Argon2id); add a strength hint and "store it apart from the file" on the export screen | **Built (step 12):** the export screen explains, beside the passphrase field, that anyone with the file can guess offline, suggests five or more random words or a password manager, and says to store the passphrase apart from the file. No strength meter: it could only guess, and the 15-character minimum and bounded Argon2id stay the checks |
| T19 | Medium, operational | Direct SQL writers bypass restore coordination | **Accept**: anyone who can write the database is outside every application control | — |
| T20, T21, T24, T27 | Low, accepted | — | No change | — |
| T22 | Medium, operational | The ingress checker cannot see whether TLS uses a hybrid post-quantum exchange; Java 21 outbound TLS has none | **Build:** the checker reports the negotiated group when OpenSSL 3.5 or later is available. Outbound waits for JDK support (JEP 527), recorded as the trigger | **Built (step 10):** with OpenSSL 3.5 or later on the machine that runs it, the checker reports each address's negotiated group under `keyExchange`, offering the hybrid groups first; `--require-post-quantum` makes a classical group, or an unreadable one, fail. Outbound still waits for JEP 527 |
| T23 | Medium, accepted | Deletion is permanent; a single delete needs no password | "Recently deleted" for 30 days with restore, then purged | Next ADR (feature) |
| T25 | Medium, open | The code can be phished | Passkeys, as for T01 | Next ADR (passkeys) |
| T26 | Low, accepted | Items under a site's rules get expiry reminders only from their own date | **Build** (bugfix): such items also get the reminder the account rules would give them | **Built (step 11):** an item without its own expiry date whose policy ID names no registered policy (site rules, its own page rules, or custom account rules) takes the owner's current account window; a credential kind's ID never does |
| T28 | Low, accepted | The extension is installed by hand, unsigned; the Firefox hand-off needed a manual check | The manual check passed on December 20 (owner's Firefox walkthrough, #278): update the row. Store signing (Mozilla's free unlisted signing, the Chrome Web Store) waits on the owner's developer accounts, as D28 says | Docs now; signing on his decision |
| #381 | 4 development-package findings accepted until January 15, 2027 | tar 7 in the Web build tools | `node-gyp` 13.2.0 now uses tar 8; `pacote` 22.0.2 (through Angular CLI) still uses tar 7. **Done (D31, December 20, 2026):** Manager Web moved to Angular 22, whose CLI no longer uses `pacote`; the lockfile holds no `tar` and the acceptances are removed | Done |

Running more than one API instance with the keyring on stays refused by design (D23); it is a missing feature, not an open risk.

### 6. Build order

T02 first, because it closes M1. Each step is its own PR, reviewed by the review agent with an M-b decision comment, and merged only after the owner's yes.

1. **API:** bearer routes refused to browser pages; idle and total limits for browser sessions; reveal budget and `/browser/unlock`; settings, negative tests and failure-path tests.
2. **Manager Web:** production builds cookie-only, with the HTTPS message; Trusted Types in the CSP and the Angular build; the unlock prompt and idle sign-out; "Recent activity on this account".
3. **CI:** Safari mode of the browser-session fixture on a macOS runner; the fixture also covers the reveal budget and idle expiry in Chrome and Firefox.
4. **Docs:** T02 row, operator pages (the split-address setup moves to the same-origin proxy; the test deployment drops `KEYNEST_SESSION_TRANSPORT=bearer` on Vercel), roadmap, CHANGELOG. Then the owner's decision on T02 and M1.

After that, the "Build" items of §5 in this order, each its own PR: T11 canary and debug-log refusal; T15 attestations, SBOM and image scan; T05 automatic floors; T10 tools setting; T12 backup warning; T08 and T22 checker additions; T26 reminder fix; T18 export hint; #381. Bugfix and docs items merge under D17 with a brief; security updates and features wait for his yes. The "next ADR" items (passkeys, metadata sealing, recently deleted, the zero-knowledge study) are proposed one at a time for his acceptance, in that order unless he picks another.

### 7. Questions for the owner, with the maintainer's suggestions (answered: all four accepted, D30)

1. **Manager Web uses only the cookie session in production builds**; a setup with Manager Web and the API on separate addresses must put them behind one address (as the Vercel test deployment already does). Suggestion: yes.
2. **Browser sessions end after 30 idle minutes and 12 hours in all, and 10 reveals in 5 minutes ask for the password again.** Suggestion: yes, with these numbers as defaults an operator can change within the stated bounds.
3. **Real Safari on a GitHub Mac runner counts as the Safari check for M1**, while a hand walkthrough in Safari stays recorded as untested. Suggestion: yes, as D12 did for the first-run time.
4. **The plan in §5**: build the listed fixes after T02; write the next ADRs for passkeys, metadata sealing, recently deleted and the zero-knowledge study; accept T09/T13 (application part), T18 and T19 as stated. Suggestion: yes.

## Consequences

- No production Manager Web build holds a token a script can read. Operators with Manager Web and the API on separate addresses must add a same-origin proxy before upgrading; the build tells them so and the docs show how. The owner's Vercel test deployment needs `KEYNEST_SESSION_TRANSPORT=bearer` removed.
- Owners sign in more often (after 30 idle minutes or 12 hours) and type the password after 10 reveals in 5 minutes. Operators can widen both within bounds.
- Scripts and the future CLI keep the bearer; a browser page cannot use it.
- CI gains a macOS job; Safari breaks become visible on pull requests.
- T02 moves to Medium with a stated residual; M1 closes only on the owner's word.
- The register gets a dated plan for every open or accepted-with-gaps row, so the 1.0 test ("every High and Medium item fixed or explicitly accepted in an ADR") has one place to check.

## Threat model

T02's row is rewritten in build step 4 with the controls as built. Rows changed by §5 are updated in the PR that builds each item.

| Threat | Control |
| --- | --- |
| A script reads the session token and uses it elsewhere | No token in page reach in production builds (HttpOnly cookie only); development builds say so on screen |
| An injected script reads the typed password and mints a bearer | Bearer routes refuse any request carrying `Origin` or `Sec-Fetch-Site` while browser sessions are on |
| An injected script reveals the whole Vault | 10 reveals per 5 minutes per session, then a password (and code) step; each reveal is an event the owner can see |
| A script waits for the owner to walk away | 30 idle minutes end the session; 12 hours at most |
| DOM injection through an unsafe sink | Trusted Types enforced where the browser supports it; existing `script-src 'self'` with no inline script |
| Safari behaves differently on cookies | Real Safari in CI on every session change and daily |

## Rollback

Each step can be rolled back on its own by deploying the previous release; no step changes the database format except the reveal budget's table, which the previous release ignores. Setting the reveal budget to `off` and the idle limit to its maximum restores today's behaviour without a downgrade. Rolling back step 2 brings back bearer builds and with them T02's first residual; the threat model would then say so again.
