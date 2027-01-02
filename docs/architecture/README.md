# Architecture decisions

An ADR records an accepted decision and its context. Use the [design index](../design/README.md) for proposals and the [threat model](../security/threat-model.md) for current system boundaries.

| Area | Decisions |
| --- | --- |
| Platform and implementation | [0002 Platform and stack](decisions/ADR-0002-platform-and-stack.md), [0005 Toolchain](decisions/ADR-0005-java-and-toolchain-policy.md), [0008 Database migrations](decisions/ADR-0008-versioned-database-migrations.md) |
| Cryptography and key custody | [0001 Crypto model](decisions/ADR-0001-crypto-model.md), [0003 Keynest Seal](decisions/ADR-0003-keynest-seal.md), [0006 Vault key and AAD](decisions/ADR-0006-manager-vault-key-and-aad.md) |
| Password policies and AI | [0004 Policy schema](decisions/ADR-0004-password-policy-schema.md), [0010 Ephemeral BYOK](decisions/ADR-0010-ephemeral-byok-policy-explanation.md), [0011 Account policy](decisions/ADR-0011-account-password-policy.md) |
| Accounts and logs | [0007 Session transport](decisions/ADR-0007-session-token-storage-and-browser-transport.md), [0009 Security events](decisions/ADR-0009-sanitized-http-security-events.md), [0017 Owner-wide sign-out](decisions/ADR-0017-owner-wide-session-revocation.md), [0018 Password change](decisions/ADR-0018-account-password-change.md) |
| Portable backups | [0012 Backup container](decisions/ADR-0012-portable-backup-container.md), [0013 Vault export](decisions/ADR-0013-authenticated-vault-export.md), [0014 Restore foundation](decisions/ADR-0014-native-restore-foundation.md), [0015 Authenticated restore](decisions/ADR-0015-authenticated-native-restore.md), [0016 Restore conflict review](decisions/ADR-0016-restore-conflict-resolution.md) |

## Accepted follow-on designs

[0019 AI egress](decisions/ADR-0019-ai-egress-boundaries.md) and [0020 Agent trust](decisions/ADR-0020-agent-trust-boundaries.md) were accepted in maintainer-approved #327. They define requirements for later work; acceptance is not evidence of implementation, provider verification or enabled agent access.

[0021 Verified-email activation](decisions/ADR-0021-verified-email-activation.md) was accepted in #335. Its first implementation slice merged through #337 / #336: direct signup is retired and existing owners retain access. The [internal verification state](verification-state.md) merged through #339/#340 adds bounded digest-only challenges and single-claim delivery jobs. The [TLS SMTP/mailbox adapter](../operators/verification-mail.md) merged through #341/#342; the [application use cases](account-verification-use-cases.md) merged through #343/#344, and public/authenticated API, Web confirmation and configured polling merged through #345/#346. Real selected-mailbox and deployment/recovery acceptance remain open under #338.

[0022 Session transport provenance](decisions/ADR-0022-session-transport-provenance.md) was accepted and merged through #349/#351. It reserves an unusable cookie namespace and constrains bearer authority; cookie issuance/CSRF and the full transport amendment remain separate review and implementation work.

[0023 First-owner bootstrap](decisions/ADR-0023-first-owner-bootstrap.md) was **accepted** on December 2, 2026 (#399/#402): a one-time setup token from the log creates the first owner once per installation (recorded in a single-row claim table), plus a development-only log mail transport. Implementation follows in focused PRs with the evidence the ADR requires.

[0024 Seal v2 envelope](decisions/ADR-0024-seal-v2-envelope.md) was **accepted** on December 5, 2026 by the maintainer under the owner's delegation (D12, #432, refs #415): an authenticated header (key ID, suite, extensions), a suite registry with reserved post-quantum and hybrid key-wrapping suites, dual read, a migration that also strengthens legacy item AAD, and an operator-held format floor. Implemented and merged December 6–7 (#444, #446, #448, #451, #452), with the owner's smoke run and evidence follow-ups open in #449. The v2 writer, the migration and the floor are operator settings that default off.

[0026 Keyring, per-user data keys and rotation](decisions/ADR-0026-keyring-and-rotation.md) was **accepted** on December 11, 2026 (#456; owner decisions D14 and D18). Acceptance also covers the Keynest state directory rules it uses from ADR-0025 part 2. Its first slice is implemented (#488 to #494, D19), and the keyring is on by default; the second slice (data key rotation by code, scheduled rotation, the compromise procedure and unlock at startup) is implemented too (#500, #503, #504, #513). It covers:
- a master key in an automatic key file in the Keynest state directory, with optional unlock at startup;
- per-user data keys wrapped by the master key;
- manual and six-monthly scheduled rotation, with retired keys retained for restores;
- migration from the server-wide key;
- encrypted keyring backups and a CI rotation drill.

External key services come later. One-time codes go to an owner-only file in the state directory, never the API log.

[0025 Vault rollback detection](decisions/ADR-0025-vault-rollback-detection.md) was **accepted** on December 13, 2026 (#453; owner decisions D13, D21 and D22). It is implemented: the anchor (#505 to #511, on by default with the keyring), item AAD v2 with its floor (#515) and the browser check (#516). It covers same-format rollback, the T05 residual risk left after ADR-0024, with three parts:
- a per-item generation bound in a new item AAD v2;
- an operator-held, HMAC-authenticated anchor in a dedicated Keynest state directory, checked on every read and at startup;
- a browser check, on for every account.

It also describes re-anchoring after a database-backup restore, with codes in an owner-only file. The anchor is on by default, per user, with scheduled compaction, covers item details, and is off whenever the keyring is off. It is built first; item AAD v2 and the browser check follow. The administrator level is designed later.

[0027 Shared security state and running more than one API instance](decisions/ADR-0027-shared-security-state.md) was **accepted** on December 14, 2026 (#520, M2 Track A, review E3; owner decision D23) and is implemented: every step of its part 9 merged between December 14 and 15 (#521 to #530), ending with the operator page, the T13 row and the two-instance test (#530). It moves rate limits, sign-in budgets, restore plans, scheduled-job leases and a durable copy of security events into PostgreSQL, and says what running several instances means: supported with the keyring off, while an installation with the keyring on stays at one instance and refuses a second one at startup.

[0028 Vault health report](decisions/ADR-0028-vault-health-report.md) was **accepted** on December 16, 2026 (#533, roadmap C2, M2 Track C; owner decision D24). It adds an on-demand check that opens the owner's items in memory and reports passwords that fail the account's current rules, passwords shared between items, expired or soon-expiring items and, as information only, passwords unchanged for over a year. It stores nothing: reuse is found per request under a throwaway key. Implementation follows its build order: API, then Web, then docs.

[0029 Manager second factor: authenticator codes and recovery codes](decisions/ADR-0029-manager-second-factor.md) was **accepted** on December 16, 2026 (#537, #45, roadmap C5, M2 Track A; owner decision D25). It adds optional authenticator codes (TOTP) to Manager sign-in for bearer and browser sessions, with ten single-use recovery codes and an operator removal path by one documented database statement. Turning it off and making new recovery codes need the password and a code; other sensitive actions keep the password only. It is built in three steps: API, browser sign-in and Web, docs.

[0030 Policy interoperability: site password rules, change-password links and a length-and-blocklist preset](decisions/ADR-0030-policy-interoperability.md) was **accepted** on December 16, 2026 (#541, roadmap C3, M2 Track C; owner decision D26). It adds a version 2 policy schema with character sets and runs, reading and writing the Password Rules language, a pinned copy of the shared site rules and change-password pages used for Vault items, and a NIST-style length-and-blocklist preset.

[0031 Credential kinds and factor separation](decisions/ADR-0031-credential-kinds.md) was **accepted** on December 19, 2026 (#548, roadmap C4, M2 Track C; owner decision D27). It adds five kinds of Vault item (website password, backup passphrase, API token, authenticator key and recovery codes), each checked against its own rules, binds the kind to the envelope through the policy ID already in the item AAD, and keeps a website's authenticator key and recovery codes in items of their own. It was built on December 19 (#549, #550, #551 and the docs).

[0032 Browser companion: read a page's password rules and hand them to the Manager](decisions/ADR-0032-browser-companion.md) was **accepted** on December 20, 2026 (#553, roadmap C7, M2 Track C; owner decision D28). It adds a button-only browser extension for Chrome, Edge and Firefox that reads the password rules a page declares on its password fields, never their values, and hands them to Manager Web in the same browser, where the owner confirms them as rules for one unlisted item. The rules string is bound to the envelope through a digest in the policy ID. No autofill, no network calls from the extension and no new token type.

[0033 Closing the open security risks: the browser credential (T02) first, then the rest of the register](decisions/ADR-0033-open-security-risks.md) was **accepted** on December 20, 2026 (#562, M1 closeout; owner decision D30). It removes the script-readable session token from production builds of Manager Web, closes the bearer routes to browser pages, adds Trusted Types, shorter browser sessions and a reveal budget with a password step, tests real Safari in CI, and sets a plan for every other open or accepted-with-gaps threat-model row.

[0034 Passkeys as a second factor that cannot be phished](decisions/ADR-0034-passkeys.md) was **accepted** on December 21, 2026 (#578, ADR-0033 §5, T01 and T25; owner decision D33). Passkeys after the password, only while two-step sign-in is on, with an opt-in **Passkey required** switch that stops authenticator codes on every route; webauthn4j-core as the one new dependency. Built December 21 in four steps (#579, #580, #581 and the guides); Safari untested.

[0035 Sealing Vault item metadata](decisions/ADR-0035-metadata-sealing.md) was **accepted** on December 22, 2026 (#583, ADR-0033 §5, T07 and T27; owner decision D34). Seals each item's label, URL, username, own rules and full policy ID under the owner's data key, with search and sort in memory on the server; kinds, counts, links and dates stay plain. Built on December 22, 2026 (#584, #585).

[0036 Recently deleted Vault items](decisions/ADR-0036-recently-deleted.md) was **accepted** and **built** on December 22, 2026 (#586, ADR-0033 §5, T23; owner decision D35). Deleting moves an item to Recently deleted for 30 days (an operator setting from 1 to 90), where the owner can recover it without a password or delete it permanently with the account password; a job purges it after that. Built in three steps: the API (#587), Manager Web (#588) and the guides, with the [operator page](../operators/recently-deleted.md); T23 is now Low, accepted.

[0037 Zero-knowledge study: where Vault items are opened](decisions/ADR-0037-zero-knowledge-study.md) was **accepted** on December 22, 2026 (#590, ADR-0033 §5, T06; owner decision D36). Keynest stays server-managed and says so; full zero knowledge is a later project that needs a store-signed extension or native app and an outside review; opt-in items sealed on the owner's device may follow the AI plan; the AI plan uses names, addresses, rules and dates, never secrets.

[0038 The AI plan](decisions/ADR-0038-ai-plan.md) was **accepted** on December 22, 2026 (#591; owner decision D37). It orders the AI and agent work: policy help (rules from pasted text checked by two parsers, plus an impact preview without AI), then the owner's own model, `keynest run` with scoped tokens, read-only MCP tools and grants approved with fresh proof, each with its own ADR and the owner's yes.

[0039 Policy help](decisions/ADR-0039-policy-help.md) was **accepted** on December 22, 2026 (#592, step 1 of ADR-0038; owner decision D38). An impact preview for account rules without AI, and Password Rules suggested from a site's pasted text, checked by two parsers before the owner applies them, behind its own off-by-default switch; built in three steps.

[0040 Google Gemini as a second AI provider](decisions/ADR-0040-gemini-provider.md) was **accepted** on December 23, 2026 (#598; owner decision D39). A Gemini adapter behind the same `AiProvider` port, at one fixed Google address, with the owner's key per request and the same limits and output checks, off until the operator sets a Gemini model; Manager Web names the provider and notes Google's free-tier data terms.

[0041 An owner's AI provider key, saved and confirmed once per session](decisions/ADR-0041-saved-ai-keys.md) was **accepted** on December 28, 2026 (#605; owner decision D41). One provider key per owner and provider, sealed like the authenticator secret, saved only with two-step sign-in on, and used after one code or passkey per browser session; off by default. Using a key once stays. The policy help success test it waited for passed on December 31, 2026. Its API is built (step 1); Manager Web and the guides are not yet.

[0042 Any AI provider, chosen by the user](decisions/ADR-0042-any-ai-provider.md) was **accepted** on December 31, 2026 (#617, step 2 of ADR-0038, widened at the owner's request; owner decision D42). Users pick from a reviewed list of providers, each at an address fixed in code: OpenAI repaired, Anthropic, Kimi, DeepSeek, Mistral, Groq, OpenRouter, Grok, Together AI, Fireworks AI, Cerebras and Z.ai. Only the operator can add other servers, such as a model of their own. The page says where the text goes and which providers nobody has tried with a real key. All five steps are built: OpenAI repaired, the list, the label and the data notices, then Anthropic, then five more, then servers of the operator's own, then the last five.

[0043 `keynest run`: a command that starts with chosen Vault secrets](decisions/ADR-0043-keynest-run.md) was **accepted** on December 31, 2026 (#620, step 3 of ADR-0038, roadmap C8 and D4; owner decision D43). A token limited to chosen items and at most 90 days, for one route, and a command that starts a program with those secrets in its environment. Off by default. It amends ADR-0020 to allow that one kind of token. All four steps are built: the API, the page, the command, and the release files and [guide](../manager/keynest-run.md).

[0044 Read-only agent tools over MCP](decisions/ADR-0044-read-only-agent-tools.md) was **accepted** on December 31, 2026 (#622, step 4 of ADR-0038, following ADR-0020; owner decision D44). An owner approves an AI agent in Manager Web and can disconnect it; the agent reads only public password rules, never the Vault. Off by default. All three steps are built.

[0045 Breach helper](decisions/ADR-0045-breach-helper.md) was **built** on December 31, 2026 (owner decision D45). The owner enters a company or website and the day of a breach, and sees which saved logins it affects, whether each changed since and where else its password is used, without AI. Optionally an AI provider fills in that form from a pasted breach email, after Keynest takes private details out and shows what is left. Off by default. Not yet tested with a real provider.

[0046 Fix refused rules](decisions/ADR-0046-fix-refused-rules.md) was **accepted** on January 1, 2027 (#636, owner decision D47). When a website refuses a password, the owner says what its error said, and Keynest adds that to the item's own rules and shows what changed, without AI. Optionally an AI provider of the owner's choice fills in that form from the pasted error, and gets nothing else. Both are **built**; the AI part is off by default and not yet tested with a real provider.

[0047 Agent access you approve](decisions/ADR-0047-agent-access-you-approve.md) was **accepted** on January 2, 2027 (#642, step 5 of ADR-0038, following ADR-0020; owner decision D48). An AI agent asks for one run of a command the owner wrote down beforehand, the owner approves it with a passkey, and a helper on the owner's computer runs it with the login. Keynest never gives the agent the login, though a hostile agent in the owner's own account could still take it from the running command. Build steps 1 to 3 are built and off by default: the setup and the runs on the server, and the helper program. There is no page yet, and no way for an agent to ask. No real login may be used with it before an independent security review.

## Proposed decisions

None is open.

Proposed ADRs record designs under review and authorize no implementation until a maintainer decision accepts them.
