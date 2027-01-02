# ADR 0034 — Passkeys as a second factor that cannot be phished

## Status

**Accepted** — December 21, 2026 (America/Sao_Paulo), #578, owner decision D33 ([roadmap §7](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions)). Proposed the same day. The first of the four "next ADR" items that ADR-0033 §5 listed and the owner accepted with it (D30): passkeys, metadata sealing, recently deleted and the zero-knowledge study, proposed one at a time. It answers the open part of threat-model rows **T01** (a phished password and code still sign in) and **T25** (the authenticator code can be phished). 

**Built** in the four steps of §11: the API (#579), Manager Web (#580), real Firefox in CI (#581) and the guides, all on December 21, with the [operator page](../../operators/passkeys.md). Passkeys in Safari are untested until a hand check on a Mac (§14).

**Owner decision, December 21, 2026 (D33).** Asked whether to accept this ADR with the maintainer's four suggestions in §12, the owner answered: "Accept ADR-0034". So:
1. Passkeys are a second factor after the password, not instead of it.
2. Passkeys can be added only while two-step sign-in is on; the authenticator app and recovery codes stay as fallback, and an opt-in **Passkey required** switch stops authenticator codes on every route. Recovery codes stay phishable.
3. webauthn4j-core is the one new runtime dependency, pinned and reviewed in build step 1.
4. It is built now in the four steps of §11; each build PR still needs the owner's yes before it merges.

**Amended by [ADR-0043](ADR-0043-keynest-run.md) (owner decision D43, December 31, 2026).** §5 gains one more purpose, making a run token.

**Amended by [ADR-0047](ADR-0047-agent-access-you-approve.md) (owner decisions D48 and D49, January 2, 2027).** For agent access only, a passkey alone confirms a step, without the password again, in a session that was already given the password and a second step. This is an exception to point 1 of D33, which the owner confirmed by itself the same day (D49). There the check of the person is required, and each challenge is bound to the exact thing it confirms. §5 gains four purposes: starting a helper, allowing a task and letting an agent ask are built, approving a run isn't yet.

## Context

ADR-0029 gave Keynest an optional second factor: a six-digit authenticator code (TOTP) and ten recovery codes. It stops a stolen or guessed password. It does not stop phishing: a page that looks like Manager Web can ask for the password and the current code and pass both to the real API within the code's 90 seconds. ADR-0029 left passkeys out as "a larger design: public keys (D11), origin binding with split-origin installs, and recovery", and ADR-0033 named them as the next ADR for T01 and T25.

A passkey is a WebAuthn credential: a key pair made by the owner's authenticator (a phone, a laptop's platform authenticator, a password manager, or a security key), with the private key kept there. At sign-in the browser asks the authenticator to sign a server challenge together with the page's origin. A look-alike site has another origin, so the browser will not use the passkey there, and a signature relayed from it would name the wrong origin. That is why it cannot be phished.

What exists to build on, checked December 21, 2026 on `main` f9cdc03:

- Two-step sign-in (ADR-0029): `POST /api/v1/auth/login` and `/api/v1/browser/login` answer `{"secondFactorRequired":true,"challenge":…}` after a correct password; `…/login/second-factor` finishes with a code or a recovery code. Challenges are single use, live 5 minutes, allow 5 attempts, are shared by every instance and count failures in the per-identity sign-in budget (ADR-0027 §3).
- Production Manager Web builds use the cookie session on one address (ADR-0033 §1, D30). `KEYNEST_BROWSER_ORIGIN` names that address; the API already checks `Origin` against it.
- The reveal budget's unlock (`POST /api/v1/browser/unlock`, ADR-0033 §2) takes the password and, with two-step on, a code or a recovery code.
- The API uses Spring Security's web module but its own session code. No WebAuthn library is in the build.
- Manager Web's browser tests run in Playwright's Chromium, which can add a virtual authenticator through the Chrome DevTools Protocol. The Safari check runs real Safari on a GitHub macOS runner through `safaridriver`, which has no virtual authenticator. The packaged Compose fixture also runs Firefox.

## Decision

### 1. What a passkey does in Keynest

- A passkey is a **second factor** after the password, like an authenticator code. Signing in with a passkey alone, without the password, is not part of this ADR (§10).
- An owner can add passkeys **only while two-step sign-in is on**. The authenticator app and the recovery codes stay as the way back when every passkey is lost, and as the fallback a previous Keynest release understands (§9).
- At sign-in in the browser, an owner with a passkey is offered the passkey first, with **Use an authenticator code** and **Use a recovery code** as the other ways in.
- **Passkey required** (an account switch, off by default, available once the owner has a passkey) is what makes an account resistant to phishing. While it is on, **no route takes an authenticator code**. Today four routes take one, and each changes:

| Route | Takes today | With **Passkey required** on |
| --- | --- | --- |
| `…/auth/login/second-factor` (bearer) | Code or recovery code | Recovery code only |
| `…/browser/login/second-factor` | Code or recovery code | Passkey or recovery code |
| `…/browser/unlock` (reveal budget) | Password and code or recovery code | Password and passkey or recovery code |
| `…/account/second-factor/recovery-codes` | Password and code | Password and passkey |
| `…/account/second-factor/disable` | Password and code or recovery code | Password and passkey or recovery code |

- The new passkey routes of §5 follow the same rule: adding a passkey needs a passkey, and turning the switch off takes a passkey or a recovery code. Removing the last passkey is refused while the switch is on.
- **Recovery codes stay phishable.** They are the way back when every passkey is lost, so they keep working with the switch on. A phishing page could ask for one; the Web says a recovery code is only for a lost device, and every use appears in Recent activity (ADR-0033 §2) and leaves one fewer code. The threat model keeps this as residual risk.
- With the switch on, a script that signs in with a password and a code stops working; the user guide says so, and scoped tokens for scripts remain C8.
- Turning two-step sign-in off (ADR-0029 §2) also removes the owner's passkeys and the switch, so an account never has passkeys without its fallback. Turning it on again starts with no passkeys.

### 2. Where passkeys work

- Passkeys work on the **browser session routes** only. The relying party is Manager Web's address: the RP ID is the host of `KEYNEST_BROWSER_ORIGIN`, and the only accepted origin is that origin exactly. A new setting, `KEYNEST_PASSKEY_RP_ID`, may name a parent domain of that host (checked at startup to be a registrable suffix of it, never a public suffix) for installations that expect to move Manager Web between subdomains.
- With browser sessions off, or no `KEYNEST_BROWSER_ORIGIN`, passkeys are off: the routes answer `404` and the Account page does not offer them. The bearer routes never take a passkey; they keep codes and recovery codes.
- The origin must be `https`, or `http://localhost` for development; an IP address is refused as an RP ID. Startup checks both. The parent-domain option is safe only because the single-origin check stays: no other subdomain is accepted. (WebAuthn's Related Origin Requests would allow several origins; it is not used.)
- Changing the address or the RP ID makes every passkey unusable, because the authenticator binds each one to its RP ID. Owners with **Passkey required** then sign in with a recovery code, which also turns the switch off (§5), and add new passkeys. The operator page says to ask owners to turn the switch off, or to have their recovery codes, before moving an installation.
- When passkeys are off on an installation (browser sessions off or no origin), the switch is not enforced and codes work again, so no owner is locked out by a configuration change; startup logs how many accounts have it on. Only the operator can make that change.

### 3. Library

- WebAuthn verification uses **webauthn4j-core** (Apache 2.0), the library Spring Security's own passkey support is built on. It parses and checks registration and sign-in responses (client data, authenticator data, COSE keys, signatures, flags) to the W3C Web Authentication Level 2 rules. Keynest writes the ceremony state, storage and policy around it. The exact version is pinned in build step 1 with its own dependency review (licence, maintenance, transitive dependencies, known advisories), and the dependency inventory and OSV scan cover it like every other dependency.
- Its test module, or an equivalent authenticator emulator, is used in tests only.
- Writing WebAuthn verification by hand was rejected: the CBOR, COSE and flag rules are easy to get subtly wrong, and a mistake there is a sign-in bypass.

### 4. Registration and sign-in rules

| Choice | Value | Why |
| --- | --- | --- |
| Attestation | `none` | Keynest does not restrict which authenticator an owner uses. The AAGUID the authenticator reports is kept for display only and never trusted |
| Algorithms | ES256 (−7), EdDSA (−8), RS256 (−257), in that order | What current authenticators make; §8 records the post-quantum position |
| User presence | Required | A signature without a touch or confirmation is refused |
| User verification | `preferred`, not required | The password is the first factor; a security key without a PIN still counts as a second factor |
| Resident key | `preferred` | Most passkeys are discoverable anyway, and it keeps §10 open; on a hardware key it uses one of its few slots, which the Web mentions |
| User handle | 32 random bytes per account, made once | Never the email; a handle returned at sign-in must match the account's |
| Backup flags | Backup-eligible fixed at registration; backed-up updated at each use | A passkey whose eligibility changes is refused |
| Client data | Type, challenge and origin checked; `crossOrigin` must be false and `topOrigin` absent | No sign-in from inside another site's frame |
| Sizes and time | Credential IDs up to 1,023 bytes; a 5-minute timeout in the options, the challenge's life | The WebAuthn limit, and a prompt that ends with its challenge |
| Extensions | None requested; any returned are ignored | Nothing depends on them |
| Challenge | 32 random bytes, single use, 5 minutes, digest stored, shared by every instance | Like ADR-0029's sign-in challenges |
| Excluded credentials | The owner's existing passkeys | The same authenticator is not registered twice |
| Allowed credentials at sign-in | The owner's passkeys, sent only after the correct password | IDs reveal nothing before the password is right |
| Signature counter | If the stored and the new counter are both zero, accept; otherwise the new one must be greater. A refusal is an event | A cloned security key is caught; synced passkeys always send zero |
| Limit | 10 passkeys per account, names up to 64 characters | Bounded storage and a readable list |

At sign-in the API also checks that the passkey belongs to the account that passed the password step, that the challenge was issued for that step and that transport, and that the account still has two-step on and the same password hash (as ADR-0029 §3 does for codes). A wrong or refused passkey counts one attempt on the challenge and one failure in the per-identity budget, exactly like a wrong code, and the answer is the same generic `401`.

### 5. API shape

All routes are owner-scoped, browser-session only, CSRF-protected, `no-store`, and in `RATE_LIMITED_POSTS`.

| Route | Needs | Does |
| --- | --- | --- |
| `GET /api/v1/account/passkeys` | Session | Lists name, created, last used, and whether the passkey is backed up (synced); never a key or credential ID |
| `POST /api/v1/browser/passkey-check` | Session | Returns request options with a fresh challenge for one later step (unlock, adding a passkey, the switch, new recovery codes, turning two-step off). The step names its purpose, and the challenge works only for it |
| `POST /api/v1/account/passkeys/options` | Session, the account password, and a current code, or a passkey when the switch is on | Returns creation options with a fresh challenge |
| `POST /api/v1/account/passkeys` | Session, the challenge's response, a name | Verifies and stores the passkey |
| `PATCH`/`DELETE /api/v1/account/passkeys/{id}` | Session; delete also needs the password | Renames or removes one passkey. As built, `POST …/{id}/rename` and `POST …/{id}/remove`, and the last one stays while **Passkey required** is on (§13) |
| `PUT /api/v1/account/passkeys/required` | Session, the password, and a passkey; to turn it off, a passkey or a recovery code | Turns **Passkey required** on or off. As built, `POST` (§13) |
| `POST /api/v1/browser/login` (existing) | Password | With two-step on, the answer adds `passkey` request options when the owner has passkeys |
| `POST /api/v1/browser/login/second-factor` (existing) | Challenge and one of code, recovery code or passkey response | Finishes sign-in as today |
| `POST /api/v1/browser/unlock` (existing) | Password and one of code, recovery code or passkey response | Lifts the reveal budget as today |

Adding a passkey does not sign out other sessions: they already passed two-step sign-in. Turning **Passkey required** on signs out every other session of the owner, which may have been made with a code.

### 6. Storage

One migration adds two tables:

| Table | Holds |
| --- | --- |
| `account_passkeys` | ID, owner, credential ID (unique), COSE public key, algorithm, signature counter, transports, AAGUID, backup-eligible and backed-up flags, name, created and last used times |
| `passkey_ceremonies` | SHA-256 digest of the challenge, owner, purpose (registration, sign-in, unlock, switch, recovery codes, turning two-step off), the sign-in challenge or session it belongs to, expiry |

and one column, `passkey_required`, on the two-step sign-in row, plus the account's user handle. Public keys are not secrets, so nothing here is sealed. A database writer could add their own passkey; that is the same power ADR-0029 already accepts (removing the second factor), and the threat model says so. Expired ceremonies are removed by the existing cleanup job on one instance. A passkey counts only while its owner has two-step sign-in on: the check is made at every use, and the cleanup removes passkeys whose owner has it off (§9). The operator's recovery statements (ADR-0029 §5) also delete the owner's passkeys. Passkeys are not part of a Vault export or restore.

### 7. Events and Manager Web

- Events, with the account ID and never a key, credential ID or challenge: `PASSKEY_ADD`, `PASSKEY_RENAME`, `PASSKEY_REMOVE`, `PASSKEY_REQUIRED_ON`, `PASSKEY_REQUIRED_OFF`, and `AUTH_SECOND_FACTOR` and `BROWSER_UNLOCK` gain the method used. Recent activity (ADR-0033 §2) shows them.
- **Account → Two-step sign-in** gets **Passkeys**: add (password and a current code, then the browser's own prompt, then a name), the list with rename and remove, and the **Passkey required** switch with a sentence on what it stops (codes everywhere, and scripts that use them) and a suggestion to add a second passkey first.
- The sign-in dialog and the unlock prompt call `navigator.credentials.get` with the options from the API and fall back to the code fields when the owner chooses or the browser has no passkey. No new Web dependency: the WebAuthn JSON helpers (`PublicKeyCredential.parseRequestOptionsFromJSON`, `toJSON`) are used where the browser has them, and a small encoder is written otherwise.
- The production CSP needs no change: WebAuthn is a browser API, not a fetch to another origin.

### 8. Post-quantum position (D11)

Passkeys use public-key signatures. There is no interoperable post-quantum WebAuthn algorithm yet: ML-DSA for COSE is still an IETF draft, and no major authenticator makes such keys. A passkey signs and encrypts nothing, so nothing recorded today can be decrypted later; the risk is that a future quantum computer, given a stored public key, could forge that passkey's signatures. So Keynest records the classical choice (ES256, EdDSA, RS256, and the fully specified Ed25519 identifier once authenticators send it) and this trigger: when ML-DSA (or a hybrid) for COSE is an RFC, WebAuthn and FIDO adopt it, webauthn4j supports it, and at least two major platform authenticators make such passkeys, Keynest adds it ahead of the classical algorithms, and owners add a new passkey and remove the old one. The stored COSE key already records its algorithm, so storage does not change; the code and the library do.

### 9. Rollback

The previous release ignores both tables, the column and the user handle. An account with passkeys then signs in with its authenticator code or a recovery code, because two-step sign-in stays on (§1); it never falls back to the password alone. **Passkey required** is not enforced by the previous release, so the account loses its phishing resistance until this release is back. If an owner turns two-step off under the previous release, its row goes and the passkeys stay behind; when this release returns, those passkeys count for nothing (they need two-step on) and the cleanup removes them. If the owner also turned it on again there, they count for nothing either: only passkeys added since two-step sign-in was last turned on count (added after build step 4). The operator page states all of this.

### 10. Not in this ADR

- **Signing in with a passkey alone**, without the password. It changes what the password protects (the Vault does not derive keys from it today) and the recovery story; a later ADR if the owner wants it.
- **Passkeys for scripts and the bearer routes.** Scripts get scoped tokens (C8).
- **Attestation policies** that allow only certain authenticators. Useful for teams; can be added without changing this design.
- **Passkeys for another site saved in the Vault.** That is a different feature (storing third-party passkeys), not sign-in to Keynest.

### 11. Build order

1. **API**: the library and its review (with its CBOR dependency), the migration, registration, sign-in, unlock and the step-up check with a passkey, **Passkey required** on all five routes of §1, events, cleanup and the recovery statements. M-b with negative tests: wrong origin, `crossOrigin` or `topOrigin`, wrong RP ID hash, a challenge from another step, purpose or transport, replayed and expired challenges, a counter that goes back or to zero, a changed backup-eligible flag, another owner's credential or user handle, user presence missing, the password changed mid-ceremony, budget counting, codes refused on every route with the switch on (bearer included), the last passkey kept while the switch is on, and passkeys ignored when two-step is off.
2. **Manager Web**: the Account section, the sign-in step and the unlock prompt. The HTTPS browser fixture against the real API (`verify-browser-session.mjs`, Puppeteer over the Chrome DevTools Protocol) adds a virtual authenticator and runs the whole flow in Chrome: add, sign in, unlock, the switch, codes refused, a recovery code accepted, remove. M-b.
3. **Firefox and Safari**: the same fixture drives Firefox over WebDriver BiDi, which may not offer a virtual authenticator; geckodriver's classic WebDriver does. Build step 3 uses whichever works, otherwise a recorded walkthrough. A virtual authenticator is not available through `safaridriver` as far as known, so Safari is a walkthrough on a Mac, recorded as untested until done.
4. **Docs**: user guide, operator page (RP ID, moving an installation, rollback), threat model, events, roadmap. Docs only (D16, D17).

### 12. Questions for the owner, with the maintainer's suggestions (answered: all four accepted, D33)

1. **Passkeys as a second factor after the password, not instead of it**, as in §1 and §10. Suggestion: yes.
2. **Passkeys only while two-step sign-in is on, with the authenticator app and recovery codes as fallback, and an opt-in "Passkey required" switch** that stops authenticator codes on every route. Suggestion: yes. The fallback keeps a rollback safe and gives a way back when every passkey is lost; the switch removes code phishing for owners who want it. Recovery codes stay as the lost-device way in, so they stay phishable.
3. **The webauthn4j-core library** as the one new runtime dependency, pinned and reviewed in build step 1. Suggestion: yes.
4. **Build it now in the four steps of §11**, with Chromium tested in CI and Firefox and Safari as stated. Suggestion: yes.

### 13. Build step 1 notes (API, December 21, 2026)

What build step 1 settled where this ADR left room, or changed on review:

- **Routes.** Renaming, removing and the switch are `POST /api/v1/account/passkeys/{id}/rename`, `POST …/{id}/remove` and `POST …/passkeys/required` (body `required: true|false`), not `PATCH`, `DELETE` and `PUT`, so that the two routes that check the password sit behind the per-client limit on `POST` routes like every other password check. **Removing the last passkey is refused while Passkey required is on** (§1); the switch is turned off first, with a passkey or a recovery code. §5's "removing the last one turns Passkey required off" is replaced by this.
- **Passkey responses** travel as one string field, `passkey` (or `credential` when adding), holding the JSON of `PublicKeyCredential.toJSON()`, up to 16 KiB; the bearer routes refuse the field.
- **Every passkey challenge is spent by its first use, right or wrong.** A refused passkey at sign-in also spends one attempt on the sign-in challenge and counts in the sign-in budget; the authenticator code still finishes that sign-in. With Passkey required on, a code sent to a sign-in route is refused without being checked, so it spends nothing.
- **RP ID setting.** `KEYNEST_PASSKEY_RP_ID` must be the origin's host or a parent domain of it with at least two labels, in lower case; anything else stops the start. Browsers themselves refuse a public suffix such as `co.uk`, so no passkey can be made there; Keynest carries no public suffix list.
- **Renaming and removing** need the session (removing also the password), not a passkey, even with Passkey required on: neither gets past a factor, and the last passkey stays. Turning the switch on also ends every open passkey challenge of the owner, so options got with a code before cannot add a passkey after. Turning two-step sign-in on deletes any passkey a previous release left behind (§9).
- **The counter rule** is checked only after the signature, so a forged response never records `PASSKEY_COUNTER_REFUSED`.
- **User handle** is kept in `account_passkey_handles`, made the first time the owner adds a passkey.
- **Tests** use a software authenticator written for the tests (ES256), not webauthn4j's test module, so every field a phishing page, a frame or a cloned key could bend is bent: `PasskeyVerifierTest` and `PasskeyHttpContract` (H2 and PostgreSQL), with `PasskeysOffHttpIntegrationTest` and `PasskeyMaintenanceTest`.

**Later fixes (December 31, 2026).** A finished sign-in's event names its account, so a sign-in with a passkey or a recovery code shows in Recent activity as §1 promised; this amends D23's "signed-in requests only" (recorded in ADR-0027). Wrong authenticator codes on the step-up routes are counted per account and close them for codes after five, sharing the count of ADR-0041 §5. The browser's prompt closes with the page or dialog that opened it, and the unlock dialog offers a passkey only to an owner who has one.

### 14. Build steps 2 and 3 notes (Manager Web and browsers, December 21 and 22, 2026)

- **Manager Web (#580).** The passkeys section sits inside Account → Two-step sign-in and shows only when the status says `passkeysAvailable`. With Passkey required on, the sign-in step hides the code field and offers a recovery code instead, and new recovery codes and turning two-step sign-in off take a passkey. A browser without WebAuthn is told to use a recovery code where Passkey required is on, since a code would be refused. Closing the browser's prompt sends nothing; a passing browser failure keeps the sign-in's passkey option, because the server spent nothing.
- **Chrome** is tested in CI: the HTTPS browser fixture adds a Chrome DevTools virtual authenticator and walks through adding a passkey, unlocking reveals, Passkey required on, signing in with the passkey and with a recovery code, the switch off and removing it. Chrome allowed WebAuthn on the fixture's self-signed `localhost` front with certificate errors ignored.
- **Firefox** is tested in CI by its own workflow (`firefox-passkeys.yml`): Puppeteer's WebDriver BiDi connection to Firefox has no virtual authenticator, so `scripts/verify-firefox-passkeys.mjs` drives Firefox through geckodriver with plain W3C WebDriver calls and the WebDriver WebAuthn extension commands. It shares the TLS front and WebDriver helpers with the Safari check (`scripts/webdriver-fixture.mjs`).
- **Safari** stays **untested** for passkeys. `safaridriver` has no virtual authenticator and a GitHub macOS runner has no Touch ID, so it needs a walkthrough by hand on a Mac (add a passkey with Touch ID or iCloud Keychain, sign in with it, unlock reveals). The Safari workflow still checks the cookie session on every pull request.

## Consequences

- An owner who adds a passkey and turns **Passkey required** on can no longer be signed in by a phishing page that collects the password and an authenticator code. A phished recovery code still works, once.
- The installation's address becomes part of every passkey: moving Manager Web to another host needs a fallback factor and new passkeys.
- One new runtime dependency, with the review and scanning every dependency gets.
- Scripts that sign in with a password and a code stop working on accounts with **Passkey required** until scoped tokens (C8) exist.

## Threat model

- **T01**: with **Passkey required**, a phished password and authenticator code no longer sign in or change the second factor. Residual: phishing a recovery code (each works once and shows in Recent activity), malware on the owner's device, a stolen session within its limits, and a database writer adding a passkey or removing the second factor.
- **T25**: the code path stays phishable unless **Passkey required** is on; recovery codes stay phishable either way; the row says so. New entries: a cloned security key (counter check), a passkey bound to the wrong RP ID after a move (operator guidance), a database writer adding a public key (as for removing the factor), and a quantum forger in the far future (§8).
- Not changed: an existing session keeps working until it expires or is revoked.

## References

- [W3C Web Authentication Level 2](https://www.w3.org/TR/webauthn-2/) and the [Level 3 draft](https://www.w3.org/TR/webauthn-3/) (JSON helpers).
- [NIST SP 800-63B-4](https://pages.nist.gov/800-63-4/sp800-63b.html): phishing-resistant authenticators.
- [webauthn4j](https://github.com/webauthn4j/webauthn4j), Apache 2.0.
- ADR-0029 (second factor), ADR-0033 §5 (T01, T25), roadmap D11 (post-quantum readiness).
