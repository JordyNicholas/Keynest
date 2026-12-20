# ADR 0032 — Browser companion: read a page's password rules and hand them to the Manager

## Status

**Accepted** — December 20, 2026 (America/Sao_Paulo), #553, owner decision D28 ([roadmap §7](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions)). Proposed the same day. Roadmap Phase 7B item C7, M2 Track C design, M3 build ([roadmap §4A](../../contributing/project/roadmap.md#4a-post-release-operating-model-and-milestones)); idea IDEA-005 (browser companion), the first design target in the [idea catalog](../../design/ideas/CATALOG.md); positioning D8 (policy intelligence). It extends [ADR-0030](ADR-0030-policy-interoperability.md) (site rules for Vault items) with rules for one item that the owner confirms, and it adds a browser extension as a new client. It changes neither the Seal envelope nor the item AAD format, adds no API token type (D4 and [ADR-0020](ADR-0020-agent-trust-boundaries.md) are unchanged) and uses no model ([ADR-0019](ADR-0019-ai-egress-boundaries.md) is unchanged). Acceptance fixes the design below; it is not evidence of implementation. Implementation is a new feature (M-a) that adds a client and changes how an item's rules are chosen (M-b review), so each build PR needs the owner's yes before it merges (D17). Build step 1, the API, is in its own PR; where the build differs from the wording below, see [Notes from the build](#notes-from-the-build).

**Owner decision, December 20, 2026 (D28).** Asked whether to accept this ADR with the maintainer's four suggestions in §9, the owner answered: "Accept ADR-0032". So:
1. The first companion is an extension that runs only when its button is pressed, as in §1.
2. It talks to Keynest only through Manager Web in the same browser, with no token of its own.
3. Rules read from a page apply to an item only after the owner confirms them, only for sites not on the reviewed list, with the same floors and warnings as site rules; the owner can also type rules for any unlisted site.
4. It is built now, in M2, in the four steps of §8, and shipped as a zip with each release, installed by hand; store listings wait for the owner's decision on developer accounts.

## Context

Keynest learns a website's password rules in one way today: the reviewed copy of the shared site list that ships inside the Manager API (ADR-0030). The copy has about 480 sites. For every other site the owner learns the rules only when the site refuses a password Keynest generated, and the Vault then refuses the password the site does accept, because the account rules apply to every unlisted item.

The page itself often says more than the list:

| Source on the page | What it carries | How common |
| --- | --- | --- |
| The `passwordrules` attribute on a password field | The full Password Rules language that ADR-0030 already parses | Rare; mostly sites that already work with Apple's password manager |
| `minlength` and `maxlength` on a password field | Length limits | Common, and the usual cause of a too-long generated password being cut or refused |
| `pattern` on a password field | A regular expression | Occasional; ADR-0030 takes no regex from outside |
| Sentences near the field ("8 to 20 characters, one symbol from !@#") | Anything | Very common; turning them into rules needs the text-to-policy interpreter (IDEA-004, Track B) |

IDEA-005 asks for a browser companion that reads the page the owner already has open and proposes rules, and leaves "the smallest companion that can ship before a full extension" to this design. The December 2 review ranked it the right first step towards a daily-use loop, provided it does no autofill until the extension trust boundary has its own ADR.

What exists to build on, checked December 20, 2026 on `main` 8701d0b:

- `keynest-policy` has the strict Password Rules parser and writer, with the ADR-0030 §1 limits (2,048 characters, printable ASCII, at most 8 required groups and 8 custom sets).
- A Vault item's `policy_id` is in the item AAD, so a value there is authenticated by every reveal. IDs in use: the Keynest default, `keynest.account.*`, `keynest.length-blocklist.v1`, `keynest.site.*` and `keynest.kind.*`. The `keynest.page.` prefix is unused.
- ADR-0030 §3 offered pasted rules for one unlisted item; the build left that option out, so there is nowhere to keep rules for one item.
- Manager Web generates in the browser from the policy it fetched and checks again on the server at save.
- In bearer mode Manager Web keeps its session token in `sessionStorage`, so a new tab must sign in again; with browser sessions (the default on one-address setups since #502) a new tab is already signed in.
- The account switch **Use websites' own rules for their Vault items** turns ADR-0030 site rules off.

## Decision

### 1. What the companion is

A small browser extension for Chrome, Edge and Firefox (Manifest V3), with one button.

- **It runs only when the owner presses its button** on the tab they have open. It asks for `activeTab` and `scripting`, which give it the pressed tab only, until that tab moves to another page, plus permission for the one Manager Web address the owner enters in its options. It has no permission for other sites, no script that runs on every page and no background work between presses.
- **It reads, it does not act.** It never fills a field, never submits a form, never reads a field's value and never stores a password. Autofill stays out until its own ADR.
- **It makes no network call of its own** and holds no Keynest token or password. All Keynest work happens in Manager Web, under the owner's existing session.
- **It reads only the top page** of the tab, not frames, in the first build.

### 2. What it reads

On a press, it reads from the tab:

- the page's address, kept only when it is `https` (or `http://localhost` for development);
- for each visible `input type="password"` (at most 10): its `passwordrules`, `minlength` and `maxlength`, and the name of its form if it has one.

It reads nothing else: no field values, no other inputs, no cookies, no page text. `pattern` is not used, because no regular expression is taken from outside (ADR-0030 §1). Requirement sentences are left to the Track B interpreter (IDEA-004), behind its own flag and ADR-0019.

What it read becomes one **page reading**: the origin, and per field a Password Rules string. A `passwordrules` attribute is taken as written; `minlength` and `maxlength` alone become `minlength: n; maxlength: m;`. The extension checks the size limits before it sends anything; Manager Web and the API parse it again with the strict parser.

### 3. How the reading reaches Manager Web

The reading never goes in a URL, so a link from another site cannot pre-fill the form, and nothing reaches access logs or browser history.

1. The extension looks for a tab already open on the Manager Web address and uses it; otherwise it opens one on **Add a Vault item**.
2. It keeps the reading in the browser's session storage for the extension (memory only, cleared when the browser closes) for at most 5 minutes.
3. Manager Web, once the owner is signed in and on the add form, announces that it is ready. The extension's script on the Manager Web address then passes the reading with `window.postMessage`. Manager Web accepts a message only when its source is its own window and its origin is its own address, the message has the expected shape and size, and a reading was asked for in the last 5 minutes. A page on another site cannot send a message that passes these checks.
4. Manager Web keeps the reading in memory only. Leaving the form drops it.

If the owner has to sign in first, the reading waits; when the 5 minutes pass, it is dropped and the owner presses the button again.

### 4. Rules for one item, confirmed by the owner

The add form shows the page reading as **Rules this page asked for**, in plain words beside the account rules, with the page's address. Several fields with different rules are listed, and none applies until the owner picks one.

- **Nothing applies until the owner confirms.** A **Use these rules for this item** button applies them to the generator and the check on save for this item only.
- **The reviewed site list wins.** When the item's address is on the copy and site rules are on, the copy's rules apply and the page reading is only shown, with any difference.
- **The account switch covers it.** With **Use websites' own rules** off, page rules are shown but cannot be applied.
- **The same floors as site rules.** The account's blocked strings and the username check still apply. The form says when the page's rules are weaker than the account rules ("This page allows at most 12 characters; your account rules ask for 16"). Rules that allow fewer than 8 characters are shown, and the owner enters that password by hand, as with listed sites.
- **The owner can type rules too.** The same field accepts a Password Rules string typed or pasted by the owner for any unlisted `https` item, which is the ADR-0030 §3 option the build left out. The companion only fills it.

### 5. How the server keeps and checks them

- The save sends the confirmed rules string with the item. The server parses it with the strict parser and the ADR-0030 §1 limits, refuses it for a listed site with site rules on or with site rules off, and refuses an item that is not a website password (ADR-0031 kinds keep their own rules).
- The item stores the string in a new column, `item_rules` (V27, nullable, at most 2,048 ASCII characters).
- The item's `policy_id` becomes `keynest.page.<the first 32 hexadecimal characters of the SHA-256 of the string>`. Because `policy_id` is in the item AAD, the stored rules are bound to the envelope: if a database writer edits `item_rules`, its digest no longer matches the ID, and Keynest lists the item's rules as unavailable and checks it against the account rules instead. The password itself still opens.
- Generation, the check on save, rotation and the health report use the stored rules, and the health report labels them **rules from the page, confirmed by you**.
- Changing the item's address keeps its rules; the edit form offers to remove them. Removing them returns the item to the account rules, or to the copy's rules when the new address is listed.
- Export and restore carry `itemRules` as an optional field, omitted when empty. Restore parses it, recomputes the digest and refuses a row whose policy ID does not match. A backup with such an item cannot be restored by a release older than the API step.

### 6. Delivery

- The source lives in `apps/browser-companion`, in TypeScript compiled with the TypeScript compiler, tested with Vitest against fixture pages. It adds no runtime dependency.
- CI builds it, runs its tests and attaches `keynest-companion-<version>.zip` to each source release, with its SHA-256.
- The first build is installed by hand: **Load unpacked** in Chrome and Edge, and **Load Temporary Add-on** in Firefox, which lasts until Firefox restarts. A listing in the Chrome Web Store and Firefox signing need developer accounts that only the owner can open, so they wait for the owner's decision (§9 question 4).
- The extension is versioned with Keynest and names the oldest Manager Web it works with. Manager Web ignores a reading with an unknown version.

### 7. API shape

- `POST /api/v1/vault/items` and `PUT /api/v1/vault/items/{id}` accept an optional `itemRules` string. A client's `policyId` must still match the one the server works out, and a client cannot choose weaker rules than the server finds (ADR-0030 §7).
- `POST /api/v1/vault/site-rules` gains an optional `itemRules` input and answers how those rules compare with the copy and the account rules (`applied`, `listed-site-wins`, `switched-off`, `cannot-apply`, `too-short-to-generate`). It stores nothing.
- No new route serves the extension. All routes work with bearer and browser sessions (CSRF-checked for writes).

### 8. Build order

1. **API:** V27, `itemRules` on save, the `keynest.page.` policy ID and its check at read, the site-rules comparison, the health report label, export and restore. (One PR; M-a, M-b review.)
2. **Manager Web:** the rules field on the add, edit and rotate forms, the reading receiver with its checks, and the comparison panel. (One PR; M-a, M-b review.)
3. **Companion:** the extension, its options page, fixture-page tests, the CI build and the release zip. (One PR; M-a, M-b review.)
4. **Docs:** user guide and install steps, API pages, threat model row T28, roadmap C7. (Under D16(b).)

Each code PR goes through the review agent, an M-b decision comment, green CI and the owner's yes.

### 9. Questions for the owner, with the maintainer's suggestions (answered: all four accepted, D28)

1. **Is a button-only extension the right first companion?** Suggestion: yes. It runs only when pressed, sees only that tab and the Manager Web address, reads rules but never values, makes no network call and never fills or submits. A bookmarklet would need no install, but it could hand the reading to Manager Web only in a URL, which §3 rules out.
2. **How does the extension talk to Keynest?** Suggestion: only through Manager Web in the same browser, under the owner's existing session, as in §3. A direct connection to the API needs a token for the extension, and the roadmap keeps every new token type behind the ADR-0020 amendment (D4).
3. **When may rules read from a page apply to an item?** Suggestion: only after the owner presses **Use these rules for this item**, only for unlisted sites, only with site rules on, and with the same floors and warnings as site rules (§4). The same field lets the owner type rules for any unlisted site.
4. **Build now, or wait for M3?** Suggestion: build now, in the four steps of §8, because it uses no model, no autofill and no new token, and C6 is waiting on #449 and your publication accounts. Ship it as a zip with each release, installed by hand; a Chrome Web Store listing and Firefox signing wait until you decide to open those developer accounts.

## Consequences

- Owners can save and generate working passwords for many sites the shared list does not cover, from what the page itself declares, with one press and one confirmation.
- Keynest gains a browser client with a small, read-only permission set and no secrets of its own. Its code is a new surface for review and for supply-chain checks.
- Page rules can be weaker than the account rules for one item, as site rules already can. The owner sees this before confirming, and the account switch turns both off.
- The database gains one plaintext column per item, the rules string. It joins the metadata T07 already counts as exposed; it says how a site limits passwords, not what the password is.
- Pages that state their rules only in sentences get nothing new until the Track B interpreter exists.

## Threat model

New row **T28: a hostile page, a forged hand-off and a tampered or weak rules string for one item**, added to the [threat model](../../security/threat-model.md#threat-register) with the controls as built.

| Threat | Control |
| --- | --- |
| A page declares very weak rules to lower the owner's password | Applies only after the owner confirms, never for a listed site, never with site rules off; weaker-than-account warning; blocked strings and username check stay; under 8 characters Keynest does not generate |
| Another site links to or messages Manager Web to pre-fill rules | No reading in any URL; Manager Web accepts a reading only from its own window and origin, with the expected shape and size, within 5 minutes of a press; nothing applies without the owner's press |
| The extension becomes a way to read the owner's pages or passwords | `activeTab` only on a press, top page only, field attributes only, never values; no host permission beyond the Manager Web address; no network calls; fixture tests prove values are not read |
| A database writer edits the stored rules | The SHA-256 of the rules string is in the policy ID, which is in the item AAD; a mismatch lists the rules as unavailable and falls back to the account rules |
| A crafted rules string or backup row attacks the parser | The strict ADR-0030 parser with its size and ASCII limits on the extension, the Web and the server; restore recomputes the digest |
| A tampered extension build | Built in CI from the repository, attached with its SHA-256; installing it by hand is documented with the checksum check |

## Rollback

Each build step can be rolled back on its own. Removing the companion only removes a way to fill the field. V27 adds a nullable column, so the previous release ignores it; an item saved under page rules still opens there, because its envelope opens with the stored policy ID, and the previous release checks it against the account rules on its next change. A backup with page rules is refused by an older release's restore, so the API step's rollback note says to keep a backup taken without page rules if a rollback is planned. *(Added December 20, on the owner's request for a rollback plan:)* the export gains an option to leave items' own rules out, so the previous release can restore the file, and the operator page [Rolling back the browser companion build](../../operators/companion-rollback.md) gives the steps and a rehearsal; a test checks that Flyway, as the release before the newest migration runs it, accepts a migrated database.

## Notes from the build

These record where the build differs from the wording above. None of them weakens a control in the threat model.

- **Rules change with a new password (§5).** The item's own rules are set, replaced or removed only in a save that also sets a new password, because the policy ID they give is sealed with the password; a change without one is refused with `item_rules.needs_new_password`. A new password sent without rules keeps the item's rules while they still apply; once they no longer apply (the address moved to a listed site, or site rules were switched off), that save uses what the address finds. Editing only the address keeps them, and sending the same string back, for example with a label edit, changes nothing.
- **The digest (§5).** The policy ID names the SHA-256 of the string as stored, after surrounding spaces are trimmed; the string must be printable ASCII.
- **The comparison answer (§7).** `POST /api/v1/vault/site-rules` answers with the status `ITEM_RULES`, `LISTED_SITE_WINS`, `SWITCHED_OFF`, `NO_HTTPS_ADDRESS` or `CANNOT_APPLY`. §7 sketched the names in lower case with a separate status for rules too short to generate; the build uses the upper-case style of the ADR-0030 statuses, adds `NO_HTTPS_ADDRESS`, and leaves length to the answer's maximum: a save with `generate` under such rules is refused with `item_rules.too_short_to_generate`, and the owner can still save a password by hand.
- **Errors (§7).** A refused string answers `400` with `code` `VAULT_ITEM_RULES` and one code in `violations`: a parser code (`rules.*`) or `item_rules.listed_site`, `item_rules.switched_off`, `item_rules.needs_https`, `item_rules.not_login`, `item_rules.needs_new_password`, `item_rules.cannot_apply`, `item_rules.too_short_to_generate` or `item_rules.not_ascii`.
- **Restore (§5).** A row whose policy ID names an item's own rules but carries none (written by an export while the stored string did not match) is restored without them and reads as unavailable, as at the source, rather than refusing the whole file.
- **When stored rules are unavailable (§5).** A string that no longer matches its policy ID, or that no longer parses, gives way to the rules the item's address finds (a listed site's rules, or the account's), as rules that no longer apply do, rather than always the account rules. A backup leaves such a string out, so the row restores as unavailable.
- **The hand-off message (§3).** The reading is `{type: "keynest-companion-reading", version: 1, origin, readAt, fields: [{form, rules}]}`: `readAt` is the time of the press, and Manager Web accepts it only within 5 minutes (a minute of clock skew allowed), from its own window and origin, with that exact shape, at most 10 fields and each rules string printable ASCII of at most 2,048 characters. Manager Web announces `{type: "keynest-companion-ready", version: 1}` to its own origin when the add form opens. The page's origin goes into the address field only when that field is empty.
- **The button (§1).** The toolbar button opens a small popup that reads the page at once and says what happened (rules sent, none declared, not an `https` page, the page cannot be read, no Manager Web address yet), so one press still does the whole job.
- **Which tab (§3).** After a press the background tells a tab already on **Add a Vault item** at the saved address that a reading is waiting, and brings it forward only when its hand-off script answers that it can take it; otherwise, for example when that tab was open before the address was saved, it opens a new add form. It does not take over a Manager Web tab on another page, where the owner may have unsaved work. The background does this rather than the popup, because bringing a tab forward closes the popup.
- **The hand-off script (§1, §3).** It is registered for the saved host only when the owner saves the address and grants the permission, runs at the start of each page there in the top frame, and hands a reading over only after the add form announces itself. Match patterns carry no port in Firefox, so the registration covers the host on any port; the script posts only to its page's own origin, and the background answers only a page whose origin is exactly the saved one. Firefox forgets registered scripts when it restarts, so the background renews the registration at start-up.
- **How long a reading is kept (§3).** The background hands a reading over once and never after 5 minutes; until it is taken, the next press replaces it and closing the browser drops it. A timer that clears it at 5 minutes would need the `alarms` permission, which the companion does not ask for.
- **Release zip (§6).** CI builds `keynest-companion-<version>.zip` and its `.sha256` on every run and keeps them as the `browser-companion` workflow artifact; the zip is reproducible (fixed timestamps, files in name order) for the same Node version, which CI pins, and the locked TypeScript. The source release takes the zip from the `browser-companion` artifact of the same verified main CI run (whose **Browser companion** job is required), checks its checksum, its files and its manifest's version and permissions, lists it in `SHA256SUMS.txt` and attaches it to the GitHub release; releases are made only on GitHub (owner, December 20). Its development dependencies stay out of the release inventory, which covers Manager Web's lock that they match.
- **Development dependencies (§6).** The companion has no runtime dependency. Its tests use the same versions of TypeScript, Vitest and Playwright as Manager Web, and its lock file takes their resolution from Manager Web's lock, which the dependency scan already covers; a CI check fails when an entry is no longer in Manager Web's lock as the same version from the same place.
- **Browsers (§1, §6).** Chrome and Edge 121 or later, and Firefox 128 or later, the first Firefox that supports the `optional_host_permissions` manifest key the companion uses. CI tests the companion in Chrome. On December 20, 2026 the owner checked it by hand in Firefox on Windows: saving the Manager Web address, a press handing a page's rules to a new add form, and a second press bringing the open add form forward all passed ([#278](https://github.com/JordyNicholas/Keynest/issues/278#issuecomment-7891249452)).
