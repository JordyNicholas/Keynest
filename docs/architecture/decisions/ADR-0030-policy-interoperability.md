# ADR 0030 — Policy interoperability: site password rules, change-password links and a length-and-blocklist preset

## Status

**Accepted** — December 16, 2026 (America/Sao_Paulo), #541, owner decision D26 ([roadmap §7](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions)). Proposed the same day. Roadmap Phase 7B item C3, M2 Track C ([roadmap §4A](../../contributing/project/roadmap.md#4a-post-release-operating-model-and-milestones)); ideas IDEA-013 (policy packs) and IDEA-022 (length-and-blocklist preset) in the [idea catalog](../../design/ideas/CATALOG.md); positioning D8 (policy intelligence). It amends [ADR-0004](ADR-0004-password-policy-schema.md) (policy schema) and [ADR-0011](ADR-0011-account-password-policy.md) (account policy). Acceptance fixes the design below; it is not evidence of implementation. Implementation is a new feature (M-a) that changes how passwords are generated and checked (M-b review), so each build PR needs the owner's yes before it merges (D17). **Built December 16–19:** the library #543, the account settings #544, site rules and change-password links on Vault items #545, then the user guide and threat model row T26 ([Vault items](../../manager/vault.md#add-edit-rotate-or-delete), [operator page](../../operators/site-rules.md)). The optional operator file of common passwords (§9 question 3) followed in its own PR ([operator page](../../operators/common-passwords.md)).

**Owner decision, December 16, 2026 (D26).** Asked whether to accept this ADR with the maintainer's four suggestions in §9, the owner answered: "Accept ADR-0030". So:
1. Where a site's published rules and the account rules disagree, the site's rules apply to that item, on by default, with the difference shown and an Account switch to turn site rules off.
2. Keynest ships a pinned copy of the site list, updated only by reviewed PRs, with no network calls.
3. The length-and-blocklist preset uses the owner's blocked strings first; an optional operator file of common passwords follows in the second build step.
4. The change-password link falls back to `/.well-known/change-password` when the site list has no entry.

## Context

Keynest has one password policy per account (ADR-0011): the Keynest default or custom account rules. Generation, the check on save, rotation and the health report (ADR-0028) all use it. Three problems follow.

1. **Many sites refuse what Keynest generates.** Sites publish their own limits, often shorter maximum lengths and fixed symbol sets. The default policy asks for at least 16 characters and uses a fixed symbol set (`!@#$%^&*()-_=+[]{}?,.`). An owner whose bank allows 12 characters and only `!@#$` cannot generate a password Keynest will accept for that bank, and cannot save the bank's real password either, because the check on save applies the account policy to every item.
2. **Policies cannot be moved.** A policy can be written as Keynest JSON in the library, but the Manager has no way to load or hand over a policy file, and nothing reads or writes the format other password managers share.
3. **The default policy follows older guidance.** It requires four character types. [NIST SP 800-63B-4](https://pages.nist.gov/800-63-4/sp800-63b.html) tells verifiers to require length and to check a blocklist, and not to impose composition rules or calendar rotation. Owners who want that policy have to build it by hand.

What exists to build on, checked December 16, 2026:

| Resource | What it holds | Terms |
| --- | --- | --- |
| [apple/password-manager-resources](https://github.com/apple/password-manager-resources) `quirks/password-rules.json` | About 480 domains with their rules in the Password Rules language, plus an `exact-domain-match-only` flag | MIT (`LICENSE.md`, Apple Inc. 2020–2026) |
| Same repository, `quirks/change-password-URLs.json` | About 980 domains with the page where a password is changed | MIT |
| The Password Rules language (also the `passwordrules` HTML attribute) | `required:`, `allowed:`, `max-consecutive:`, `minlength:`, `maxlength:`; classes `upper`, `lower`, `digit`, `special`, `ascii-printable`, `unicode` and custom ASCII sets in `[...]`. Classes inside one `required` are alternatives; separate `required` lines all apply; the highest `minlength` and the lowest `maxlength` and `max-consecutive` win | Published by Apple with the repository's parser |
| W3C [A Well-Known URL for Changing Passwords](https://w3c.github.io/webappsec-change-password-url/) | `https://<host>/.well-known/change-password` redirects to a site's change page where the site supports it | W3C |

In the rules file, custom character sets appear in about 300 `required` or `allowed` rules, `max-consecutive` in about 85 and alternatives in about 160. About a quarter of the published maximum lengths are below 16. The current schema can express none of the custom sets or alternatives, and only the one fixed repeated-character pattern.

A Vault item already has a `url` and a `policy_id`, and the `policy_id` is part of the item's AAD (ADR-0011), so an item can record which rules it was saved under without a new column.

## Decision

### 1. Policy schema version 2: character sets and runs

The policy document gains `"version": 2`. Version 1 documents load unchanged and mean what they mean today.

A version 2 document may add, inside `rules`:

- `characterSets.allowed`: a list of class names (`upper`, `lower`, `digit`, `special`) and custom sets of printable ASCII characters. When present, every character of a password must come from one of them. When absent, today's behaviour holds.
- `characterSets.required`: a list of groups; each group is a list of class names or custom sets, and the password needs at least one character from each group. A group of one class is the same as today's `requireUpper` and similar flags.
- `maxConsecutive`: the longest run of one identical character (1 to 16). It replaces the single fixed regex `(.)\1{3,}`, which stays accepted in version 1 and maps to `maxConsecutive: 3`.

The sets add to the version 1 flags rather than replacing them: a version 1 document, or a version 2 document without the new fields, behaves exactly as before, and the validator and the generator read both versions through one code path from the same document (ADR-0004's "no divergent rule sets"). With sets present, the ambiguous-character and whitespace flags remove those characters from the allowed set, and each type flag draws from the allowed characters of that type. *(Corrected December 16 while starting build step 1: the earlier wording said the loader converts the flags into sets. The meaning of every document is the same, and version 1 needs no conversion.)* The generator draws only from the allowed sets and fills each required group first, as it does today for categories. When the sets and lengths cannot be met together (for example a required group that the allowed sets exclude, or more required characters than the maximum length holds), the policy fails to load, with a reason.

Limits: at most 8 required groups and 8 custom sets, each custom set of 1 to 95 printable ASCII characters. No regex comes from outside.

The browser generator (which generates locally from the policy it fetched) gets the same rules, with shared test vectors run against both the Java and the TypeScript code. The browser first receives a version 2 policy in step 2, so its part lands there.

### 2. Reading and writing the Password Rules language

`keynest-policy` gets a parser and a writer.

- **Parse:** a strict, bounded parser (input at most 2,048 characters, ASCII only: characters outside printable ASCII inside a custom set are skipped with a note, unknown properties rejected, one result for one input) turns a rules string into a version 2 policy. `unicode` is read as `ascii-printable`, as the published parser does. The result carries what the string did not say: the rest is filled from the account's current rules only where it does not conflict (for example the blocked strings and the username check stay), and the response lists which parts came from where and which account rules gave way to the site.
- **Write:** a version 2 policy becomes a rules string, with a list of the rules the language cannot carry (blocked strings, the username check, ambiguous-character exclusion when it cannot be written as an allowed set, the expiry window). Nothing is dropped silently.
- A round trip (parse, write, parse) gives the same policy; property tests and the published examples cover it, along with malformed and oversized input.

### 3. Site rules for Vault items

- Keynest ships a **pinned copy** of `password-rules.json` and `change-password-URLs.json` inside the Manager API, with the upstream commit it came from and Apple's licence text in a third-party notice. **Keynest makes no network call for them**: an update is a reviewed PR that replaces both files and records the new commit (like a dependency update), and a test checks every rule in the copy parses.
- When a Vault item's URL has an `https` host found in the copy (the host itself, or a parent domain unless the entry says `exact-domain-match-only`), the item form shows **this site's rules**, in plain words, beside the account rules.
- With site rules **on** for the account (§9 question 1), generation, the check on save, rotation and the health report use the site's rules for that item instead of the account rules, and the item's `policy_id` records it as `keynest.site.<host>.<dataset date>`. Where the site's rules do not cover something the account rules say and do not conflict with the site (blocked strings, the username check), the account rule still applies. The server finds the site's rules from the item's URL and its own copy; it never takes rules sent by a browser for this.
- The form says plainly when site rules are weaker than the account rules (for example "This site allows at most 12 characters; your account rules ask for 16").
- An item saved under site rules keeps reading after the copy changes, because the stored `policy_id` and AAD do not depend on the copy. The health report checks the item against the site's rules in the copy in force, and says so.
- An owner may paste a rules string for one item whose site is not in the copy. That is the same parse as §2, stored as a per-item custom policy in the account's policy configuration under a new ID; it changes nothing for other items. *(Offered in the third build step; it can be left out, see §9 question 1.)*

### 4. Change-password links

The Vault item view, the rotation form and the health report rows get a **Change password on the site** link for items with an `https` URL:

- the page from the copy when it has the host;
- otherwise `https://<host>/.well-known/change-password` (§9 question 4);
- never anything for a non-`https` URL, an IP address or a host with no dot.

The link opens in a new tab with `rel="noopener noreferrer"`. Keynest does not fetch it, follow it or check it.

### 5. A length-and-blocklist preset

A third built-in choice in Account settings, **Length and blocklist (NIST)**, policy `keynest.length-blocklist.v1`:

- at least 15 characters, at most 128, spaces allowed;
- no required character types, no minimum category count, no ambiguous-character exclusion;
- the username check stays on, runs of more than 4 identical characters are refused;
- blocked strings: the owner's own list (up to 20, as today), plus an optional operator blocklist file (§9 question 3);
- no expiry window.

The Keynest default does not change. New accounts keep it; the preset is chosen by the owner.

### 6. Policy files

In Account settings, under custom rules: **Load a policy file** (a Keynest JSON policy of version 1 or 2, at most 16 KB, checked against the schema and the §1 limits before anything is shown) and **Download this policy** as Keynest JSON. **Copy as site rules** gives the §2 string with its list of what it cannot carry. Loading a file shows the difference from the current rules and changes nothing until the owner saves, as today. This is IDEA-013's "policy pack": the receiver applies it; nobody pushes a policy to someone else's account.

### 7. API shape

- `GET /api/v1/vault/site-rules?url=…` returns, for an owner, the site's rules (as a policy and in plain words) and its change-password link, or `404`; no-store, rate-limited like other reads.
- `POST /api/v1/account/password-policy/convert` turns Keynest JSON into a rules string or back, with the lists from §2; it stores nothing.
- `PUT /api/v1/account/password-policy` accepts `{"mode": "length-blocklist"}` and version 2 custom rules, and a `siteRules` on/off setting.
- Generation and validation resolve the item's rules on the server when an item or URL is given. A `policyId` sent by a client must still match the one the server resolves; a client cannot choose weaker rules than the server finds.

All routes work with bearer and browser sessions (CSRF-checked for writes).

### 8. Build order

1. **Library:** schema version 2, the shared sets in the validator and the Java generator, the Password Rules parser and writer. (One PR; M-a, M-b review.)
2. **Account:** the browser generator with the shared test vectors, the preset, version 2 custom rules, policy file load and download, copy as site rules, the convert route. (One PR, plus the operator blocklist file if chosen.)
3. **Vault:** the pinned copy with its notice and parse test, site rules on items, change-password links, the health report change, and pasted per-item rules if chosen. (One or two PRs.)
4. **Docs:** user guide, API pages, threat-model row T26, operator note on updating the copy. (Under D16(b).)

Each code PR goes through the review agent, an M-b decision comment, green CI and the owner's yes.

### 9. Questions for the owner, with the maintainer's suggestions (answered: all four accepted, D26)

1. **When a site's published rules and the account rules disagree, which applies to that item?** Suggestion: the site's rules, **on by default**, with the difference shown on the form and a switch in Account settings to turn site rules off. Without this, the owner cannot save a real password for about a quarter of the listed sites. Pasted rules for a site not in the copy come in the third step.
2. **Ship the site list inside Keynest, or have the operator download it?** Suggestion: ship a pinned copy (MIT, about 140 KB in total), updated by a reviewed PR, with no network calls from Keynest. This keeps a self-hosted installation offline-capable and stops a changed upstream file from weakening rules without review.
3. **What blocklist does the length-and-blocklist preset use?** Suggestion: the owner's own blocked strings in the first build, and an optional operator file of common passwords (one per line, exact match ignoring case, up to one million lines, loaded at startup from the Keynest state directory) in the second build PR. Keynest ships no list of its own and calls no breach service (C9 stays separate).
4. **Use `/.well-known/change-password` when the site list has no entry?** Suggestion: yes. It is a W3C convention, and a site that does not support it shows its own "not found" page; Keynest never visits it.

## Consequences

- Owners can generate and save passwords that the sites they use accept, and see in plain words why an item's rules differ from their account rules.
- Keynest reads and writes the format other password managers share, and policy files move between accounts and installations.
- The NIST-style preset is one choice away, without changing the default for anyone.
- Site rules can be weaker than account rules for a given item. The owner sees this on the form, can turn site rules off, and the rules come only from the reviewed copy or the owner's own paste, never from a page or a browser request.
- The schema gains a second version. Library consumers keep version 1 unchanged; the compatibility policy for the policy schema (C6, D6) must list both.
- The site list ages between updates. Each update is a reviewed PR; an item saved under older site rules stays readable and is checked against the newer rules in the health report.

## Threat model

Proposed row **T26: weaker passwords through site rules, a poisoned site list, parser abuse and change-password links.**

| Threat | Control |
| --- | --- |
| A client sends weak rules to get a weak password accepted | The server resolves site rules only from the item URL and its own copy; client `policyId` must match |
| An upstream change weakens rules silently | Pinned copy, reviewed update PR, recorded commit, parse test |
| Crafted rules strings or policy files exhaust the parser or the generator | Size limits, ASCII only, strict grammar, §1 limits checked before generation, no outside regex |
| A change-password link leads somewhere unexpected | `https` hosts only, built from the item's own host or the reviewed copy, opened in a new tab without opener or referrer; Keynest never fetches it |
| The owner's account rules no longer protect an item | Shown on the form; switch to turn site rules off; the health report names the rules each item is checked against |

## Rollback

Each step can be rolled back on its own. Version 2 policies saved by an account before a rollback would not load in the previous version, so the rollback note in the second step's PR says to switch such accounts to the default first, as ADR-0011 does for custom rules. Items saved under site rules stay readable after a rollback, because reading does not depend on the policy; the previous version would apply account rules to their next change.

## Notes from the build

These record where the build differs from the wording above. None of them weakens a control in the threat model.

- **Policy ID (§3).** An item under a site's rules records `keynest.site.<listed domain>.<dataset date>`, where the domain is the entry in the site list that matched (the host or its nearest listed parent), not the item's own host. All subdomains of one listed site share one ID, and the ID always fits the 120 characters the Vault and the backup schema allow.
- **Change-password links (§4).** The page from the copy is used only for the item's exact host, or the host without `www.`; a subdomain never gets a parent's or a sibling's page, and falls back to its own `/.well-known/change-password` address.
- **Lookup route.** The form's lookup is `POST /api/v1/vault/site-rules` with the URL in the body, so item URLs stay out of access logs and browser history. It always answers 200 with a status (`applied`, `not-listed`, `switched-off`, `cannot-apply`), stores nothing, and is not rate-limited because it reads only the bundled copy.
- **Common passwords file (§9 question 3).** The file is named by its own setting, `KEYNEST_COMMON_PASSWORDS_FILE`, instead of being read from the state directory: the state directory opens only with the keyring on, and a read-only mount is the simpler way to ship a list. It holds no secret. Entries are kept as 8-byte SHA-256 prefixes, so a million take about 8 MB. It applies to accounts on the preset, including their items under a site's rules, since no site's rules say anything about common passwords.
- **Expiry reminders.** The site list has no expiry, so an item under a site's rules got reminders only from its own expiry date. Since ADR-0033 (T26) such an item without its own date takes the owner's current account window ([operator page](../../operators/site-rules.md)).
