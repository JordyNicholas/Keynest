# Site rules list

[ADR-0030](../architecture/decisions/ADR-0030-policy-interoperability.md) §3 and §4. The Manager API carries a pinned copy of two files from Apple's [password-manager-resources](https://github.com/apple/password-manager-resources) project, under its MIT licence:

- `password-rules.json`: the password rules some websites publish, in the Password Rules language;
- `change-password-URLs.json`: each listed site's change-password page.

They are in `apps/manager-api/src/main/resources/site-rules/`, with the licence (`LICENSE-password-manager-resources.md`) and `source.properties`, which records the upstream commit, the date of the copy and the SHA-256 of each file. They are packaged inside the API jar.

## What operators need to know

- **No network call.** Keynest never downloads, refreshes or checks these lists, or the change-password pages they name. Nothing to configure, allow or proxy.
- **Checked at start.** The API refuses to start if either file differs from the digest in `source.properties`, if a rule does not read, if an entry has a key Keynest does not handle, or if a change-password address is not `https`. A start failure here means the jar was changed after review.
- **Owners decide.** Site rules are on for every account by default. An owner can turn them off in **Account → Password policy → Websites’ own rules**; their own rules then apply to every item. There is no installation-wide switch.
- **Upgrades and rollback.** The setting is a new column (`users.site_rules_enabled`, Flyway V25, default on). Items saved under a site's rules store `keynest.site.<domain>.<date of copy>` as their policy ID; reading them never depends on the list, so they stay readable after the list is updated, after site rules are turned off, and after going back to a release without site rules, which applies the account rules at the item's next password change. Vault backups carry that policy ID like any other.
- **Expiry reminders.** Reminders without an item expiry date come from an expiry window. A built-in policy ID has its own. An item saved under a site's rules, its own page rules or custom account rules records an ID that names no built-in policy, so it takes the owner's account window as it is now (ADR-0033, T26); so does any other such ID, a restored one included. That is the window its rules carried when it was saved, unless the account rules changed since. An account on rules without a window, such as **Length and blocklist (NIST)**, gives none, and a non-login item kind never takes the account's. Manager Web gives new items a 90-day date by default, and an item's own date always comes first.

## Updating the copy

An update is a reviewed pull request, like a dependency update:

1. Take both files from one upstream commit, never from different commits.
2. Replace both files, and update `commit`, `date` and both `.sha256` lines in `source.properties`. Keep the licence file and check the upstream licence has not changed.
3. Run `mvn -pl apps/manager-api test -Dtest=SiteRulesCatalogTest`. It reads every rule, applies it over the default and the length-and-blocklist account rules, and generates and checks a password under each.
4. In the pull request, summarise what changed for sites whose rules got weaker (a lower maximum length or fewer allowed characters), because items for those sites will be generated and checked with the weaker rules from then on.

A new date gives new policy IDs to items saved afterwards; earlier items keep theirs. The [health report](../api/vault-health.md) always checks items against the copy in force and says so.
