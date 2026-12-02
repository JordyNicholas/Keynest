# Keynest — source, product and market review

**Date:** December 2, 2026 (America/Sao_Paulo)
**Status:** reviewer analysis. It proposes; it does not approve, accept or change any ADR, release gate or roadmap commitment. Roadmap changes that follow from it are marked *proposed* in [the roadmap](../contributing/project/roadmap.md) and wait for maintainer approval (§6 of the roadmap).
**Reviewed:** the `Keynest-main_1.zip` archive uploaded on December 2 (unreleased `main` after 0.1.1), compared with the 0.1.1-era archive reviewed on November 25.
**Method and limits:**
- Read the full diff (351 files), the new documentation tree, the roadmap, ADR-0019/0020, the idea catalog and about 15 production classes in full (authentication, limiter, route catalog, generator, vault, CSP delivery, quality gates). The Angular application and most of the 123 Manager classes were skimmed, not reviewed line by line.
- Did **not** build, run tests, or run the application. The sandbox has no network. Test and coverage numbers below are counted from source, not from a CI run.
- Competitor statements come from public vendor pages, press releases and trade coverage found by web search between November 25 and December 2, 2026. They are vendor claims. Several vendors publish translated or locale-variant copies of the same page. Nothing here was verified by using the products. "I found no evidence of X" means exactly that, not "X does not exist".

---

## 1. Executive summary

1. **M1 was delivered faster and better than planned.** Every H-item from the November 25 review has either merged or has a documented remaining gap: default-deny authentication, sign-in timing parity, per-identity throttling, session cleanup/revocation, password change, Fisher–Yates generation, CSP and response headers, ArchUnit, coverage floors, SpotBugs, incremental formatting. The test count roughly tripled (213 → about 615 test methods) and the evidence culture is unusually strong for a project this size.
2. **The largest open engineering item is the unwired browser-cookie transport.** About 1,800 lines across the browser-transport, session-resolver and CSRF classes, three migrations (V10–V12) and thirteen design documents exist for an HTTP path that is still bearer-only; most of that code is not reachable from any route. The goal (close T02, the JavaScript-readable bearer) is right. The cost of carrying it unwired, and of making every self-hoster run three migrations for it, is growing. It needs a wire-or-park decision (finding E1).
3. **The largest product problem is first-run.** On current `main`, a new self-hoster cannot create an account without configuring TLS SMTP and an HTTPS web origin. The documented local test path seeds owner rows directly in PostgreSQL, and the guide says plainly that this is not a production onboarding procedure. Time-to-first-vault is currently worse than at 0.1.1 (finding P1).
4. **Since 0.1.1, nearly all effort went into invisible security work.** That was the right call for M1. M2 must now deliver something an end user or integrator can feel, or adoption will not follow trust.
5. **The agent-credential space filled up during 2026.** 1Password, Bitwarden, Keeper, Proton and Dashlane have each shipped agent-related credential features (see §5). Credential brokering for agents is becoming table stakes. Keynest should implement it standards-aligned and small, and should not build its headline on it.
6. **What I could not find any competitor doing is policy intelligence:** a portable, versioned, machine-checkable password policy that drives generation, validation and rotation, explains the conflict between a site's rules and current NIST guidance, and lets a model *propose* a policy that a deterministic engine checks and a human applies. (Enterprise plans do let administrators constrain generator and master-password settings; I found none that exposes policy as embeddable data with a validator, diff and conflict explainer.) Your own idea catalog already points here. I recommend making it the headline.
7. **The second under-served area is the developer surface.** Proton Pass and Keeper ship CLIs with scoped tokens for scripts and agents. Keynest's stated audience is developers and integrators, but it has no CLI, no token-scoped access and no secret-injection path. A `keynest run`-style command plus scoped, expiring tokens is smaller and faster to ship than an OAuth/MCP stack, and it solves "use, never read" for real users.
8. **The trust model is the strategic constraint.** Keynest is server-managed (server-wide key, plaintext metadata). Every major competitor markets zero-knowledge. For self-hosting that is defensible, but it must be stated as the positioning, and the key-custody roadmap (keyring, rotation, unseal-at-boot) should be what makes the claim credible.
9. **Process risk is now a real project risk.** The roadmap is 71 KB, the markdown documentation is about 0.9 MB across 122 files (slightly more than the roughly 0.75 MB of production Java and web source it describes), and almost every change needs a maintainer chat approval. That produces rigour, but it also produces a single point of failure and review fatigue. See finding P5.
10. **Recommendation:** close M1 with three small items (cookie-transport decision, first-owner bootstrap, targeted-lockout mitigation), then run M2 as "Trust **and adoption**" with a third track for visible value (health report, policy interoperability, CLI/tokens, TOTP) while Track B concentrates on policy intelligence. The revised roadmap is in [the roadmap](../contributing/project/roadmap.md).

---

## 2. What changed since the last review

| Item (Nov 25 label) | State in this archive | Reviewer note |
| --- | --- | --- |
| H1 CSP / headers | `ApiResponseHeadersFilter`; build-time CSP bound to the compiled API origin; framing/referrer/MIME headers in both `vercel.json` roots; browser CSP lifecycle scripts | Delivered as documented. Verified in source only. T02 itself (bearer readable by JavaScript) remains open until cookie transport is wired. |
| H2 sign-in | Dummy-hash verification through the same Argon2 capacity; `LoginAttemptLimiter` keyed by HMAC of the normalised email, 5 failures / 60 s window / 30 s cooldown / 10,000 entries; signup request answers its main cases with one 202 | The timing shortcut is closed and email-first signup answers its main cases (accepted, recipient-limited, invalid binding) with the same 202. See E2 for the targeted-lockout trade-off. |
| H3 central authentication | `CentralAuthenticationFilter` + `RouteAccessCatalog` (explicit PUBLIC / OPTIONAL_BEARER / AUTHENTICATED per handler, default AUTHENTICATED) | Good design. The catalog constructor refuses ambiguous overloads. The same inventory pattern is needed for any future MCP or CLI transport. |
| H4 sessions | Scheduled bounded expiry cleanup, owner-wide revocation, password change with session replacement | Matches ADR-0017/0018. Process-local worker limits are documented. |
| H5 generator | Fisher–Yates over the whole candidate | The roadmap correctly avoids a "uniform over all valid passwords" claim. |
| H6 availability | Documented, not removed | Hashing saturation still returns 503 to every caller. Documentation is not risk acceptance. |
| H7 quality gates | ArchUnit (3 rules), JaCoCo per-module floors, SpotBugs (Max/Medium), Spotless ratchet, 7 CI checks | These are real tools wrapped by small Python gates. They are not home-made linters. The ArchUnit rule set is still thin (E4). |
| H8 onboarding | New `docs/README.md` index, task-oriented guides, `CONTRIBUTING.md`, `SECURITY.md`, `docs/security/overview.md` | Large improvement. |
| AI/agent design | ADR-0019 (AI egress) and ADR-0020 (agent trust) accepted as design; standards spike; 24-idea catalog | Strong and honest. No runtime capability was added. |

**New, unplanned in my list:** email-verified signup with SMTP delivery, V7–V12 migrations, a source-release workflow, a `docs/design/ideas` catalog.

**Size:**

| Metric | Nov 25 archive | Dec 2 archive |
| --- | --- | --- |
| Manager main Java (files / lines) | 70 / 4,813 | 123 / 9,490 |
| Manager test Java (files / lines) | 45 / 4,619 | 128 / 17,082 |
| `@Test` + `@ParameterizedTest` (Manager + libs) | 213 | 615 |
| Library main lines | 1,358 | 1,365 |
| Web TypeScript, non-spec / spec | 3,039 / 2,351 | 3,582 / 2,857 |
| Markdown files / size | 59 / 432 KB | 122 / 907 KB |

The libraries barely moved. The growth is in the Manager's security perimeter and its documentation.

---

## 3. Software-engineering analysis

### 3.1 Strengths

- **Defensive design is consistent.** Examples: `RouteAccessCatalog` defaults unknown paths to AUTHENTICATED; the login limiter hashes identifiers with a per-process HMAC key and clears buffers; the sign-in callback re-checks owner and hash under a pessimistic lock before issuing a session; `logout` uses the same owner-first lock order as other authority-revoking writers.
- **Honest claims.** Documents say "not a constant-time guarantee", "no uniform-over-all-valid-passwords claim", "not zero knowledge", "CI reliability cause not established". This is rare and valuable for a security product.
- **Tests exercise failure, not just success.** Contract classes run against both H2 and PostgreSQL, migration contract tests, negative-fixture tests for the architecture rules, rejection tests for the quality gates themselves ("verify analyzer gate rejection cases").
- **The embeddable-library claim is enforced.** Libraries cannot depend on Spring or JPA (ArchUnit), and the external-consumer job builds only against published artifacts.
- **Operational awareness.** Session cleanup batching, V7 expiry index, stopped-writer restore invalidation, documented H2/PostgreSQL lifecycle limits.

### 3.2 Findings

Severity is my judgement of impact on the stated goal (a solid, real-world option). "Source" means I read the code. "Doc" means I read only the documentation.

| ID | Severity | Basis | Finding | Recommendation |
| --- | --- | --- | --- | --- |
| E1 | **High** (delivery risk) | Source + changelog | **Unwired cookie transport.** The `Browser*` classes, `AuthenticatedSessionResolver`, `OwnerSessionProof`, CSRF state and typed password-replacement flows total about 1,800 lines. Several have zero production callers (`BrowserCookieWriter`, `BrowserHttpInput`, `BrowserSessionResolver`). V10–V12 are already in the schema, so every operator migrates for a feature that is not reachable. Each slice adds ADR-grade prose (thirteen `browser-transport` documents). | Set a decision gate: either (a) wire one end-to-end vertical slice (sign-in → cookie → CSRF-protected reveal → sign-out) behind an operator flag within M1 and delete what the slice does not use, or (b) park the remaining components and accept T02 with CSP as the mitigation until demand exists. Stop adding unwired layers. |
| E2 | Medium | Source | **Targeted lockout.** `LoginAttemptLimiter` keys on the normalised email only, across all client IPs. Five bad attempts block that account for 30 s and the changelog documents it. Anyone who knows an email can keep a legitimate owner out. Concurrent attempts on one identity are also refused while one is in flight. | Add a second key, (identity, client network), and only count failures from clients that do not hold a previously issued "known device" proof for the identity. Or use progressive backoff plus a higher per-identity cap, so an attacker's failures cannot fully block a returning device. Keep the global table bound. |
| E3 | Medium | Doc + source | **State is process-local.** Login throttle, rate limits, restore review state and security events are per-JVM. This is documented, and acceptable for one replica, but it blocks any horizontal scaling and weakens every lockout and quota statement. | Pick the shared store (PostgreSQL first, because V11 already put shared CSRF/quota state there) and migrate limiter and audit together in M2. |
| E4 | Medium | Source | **Architecture rules are thin.** Three ArchUnit rules cover library isolation and service↔controller direction. There is no cycle check, no feature-slice rule, and the `vault` package holds 22 classes (CRUD, query, export and restore) plus an `export` sub-package. Spotless is a *ratchet* (only files changed since the adoption commit), so old and new style coexist. `LoginAttemptLimiter` chains several statements per line, for example. | Add `slices().matching("dev.keynest.manager.(*)..").should().beFreeOfCycles()`, a rule that `ai`, `notification` and `auth` do not depend on `vault` internals, and move export and restore to their own package once the cycle check passes. Run the formatter over the whole tree in one dedicated PR. |
| E5 | Medium | Source (unchanged) | **Single server-wide key, no keyring.** `VaultService` loads one key and ignores the envelope's `keyId` on open. `rewrap` exists in the Seal library and is not used by the Manager. | This is already M2 (Phase 8). Add an *unseal-at-boot* option to the key-custody design (§5.4). It limits the blast radius of a leaked environment or database dump without requiring client-side cryptography. |
| E6 | Medium | Doc | **Plaintext metadata (T07)** and a JavaScript-readable bearer (T02) remain accepted risks. Any AI or agent feature that reads labels, URLs or usernames sends sensitive data to a third party. | Keep ADR-0019's rule that metadata never goes to a provider without explicit selection and redaction. Treat plaintext metadata as the argument for client-side metadata encryption *only if* a hosted or team scenario is accepted into scope. |
| E7 | Low | Source | **Hashing capacity is global.** `PasswordHashingService` returns 503 when its Argon2 slots are taken, and unknown-account logins now spend a slot on purpose. A distributed attacker can therefore deny sign-in to everyone. The limiter bounds one identity, not the aggregate. | Add an aggregate admission rule (queue with a short timeout, or a separate budget for unauthenticated attempts) and record the residual risk. |
| E8 | Low | Source | **Seal v1 header key id is unauthenticated** (documented in 0.1.1). Fine today with one key. It matters once a keyring exists. | Decide in the keyring ADR whether Seal v2 authenticates the header, with dual-read compatibility and golden vectors. |
| E9 | Low | Doc | **CI reliability.** #328 records intermittent browser-lifecycle failures with an unestablished cause. Flaky gates train maintainers to rerun, which erodes the value of strict gates. | Time-box a root-cause pass. If the cause is the shared browser scripts, add per-step artifacts and retry accounting. |
| E10 | Low | Source | **Generator output length.** `generate` produces exactly `minLength` characters. Defaults matter because users accept the first result. | Make the default generated length a policy field distinct from the minimum, or default to a comfortable length (for example 20). |

### 3.3 Structure and design assessment

- **Modular monolith with explicit seams.** `ai`, `api`, `auth`, `config`, `notification`, `policy`, `security`, `tools`, `vault` is a reasonable package split for 123 classes. The weak points are the oversized `auth` package (verification, browser transport, sessions and password change together) and the `vault` package holding export code.
- **Controller/service split is mostly respected**, and now enforced for `@Service` types. Services still throw `ResponseStatusException`, which couples them to HTTP. This is a known, documented exception. Replacing it with domain exceptions plus one mapper would be a mechanical change if the number of transports grows (HTTP, MCP, CLI).
- **Libraries are well-isolated and small** (1,365 main lines in three modules). Their API is the product for integrators, so their stability policy matters more than any Manager feature.
- **Frontend.** Standalone Angular with lazy routes, component specs and build-time CSP generation. I did not review state management or accessibility.
- **Naming.** The route and handler inventory style (`new Route("POST", ApiPaths.AUTH_LOGIN, AuthController.class, "login", Access.PUBLIC)`) uses reflection by method name. A rename is caught by the constructor check, which is good, but it is stringly typed. Annotations such as `@PublicRoute` / `@Authenticated` on handlers, with the catalog derived at startup and verified by test, would remove the duplicate list.

### 3.4 Documentation assessment

- **Strength:** one index (`docs/README.md`), task-oriented guides, accepted ADRs separated from design proposals, a security overview with limits. The new structure fixes the "agent-first" layout I criticised earlier.
- **Weakness 1, volume.** 122 files and about 0.9 MB of markdown for a 9.5 k-line Manager (and about 0.75 MB of production source overall). Each control has a document that states its own scope, evidence and rollback. That discipline is excellent until one document is wrong. There is no mechanism to detect drift between prose and code.
- **Weakness 2, narrative changelog in the roadmap.** Section 5 of the roadmap has become a dated log (hundreds of PR links). The roadmap's own rule says progress belongs in issues and the evidence record. Move the log to the archive and keep §5 to the next three actions.
- **Weakness 3, duplicates.** ADR-0019/0020 exist as "moved" stubs in two places. Keep redirects out of the tree and use the docs site's redirect mechanism, or delete them once links are updated.
- **Suggestion:** add a docs lint to CI (link check, "status" header present, no unresolved TODO) instead of relying on review.

---

## 4. Product-management analysis

### 4.1 Where Keynest stands

**Value proposition today:** a self-hosted vault with a unique, honest security story, plus Java libraries (seal, policy, generate) that are the only part an integrator could adopt in an afternoon.

**Audiences:** developers and integrators first, self-hosters second, small teams later (charter). None of them is served by a daily-use loop yet: there is no autofill, no extension, no mobile access and no CLI.

### 4.2 Findings

| ID | Priority | Finding | Recommendation |
| --- | --- | --- | --- |
| P1 | **P0** | **First-run is broken for new self-hosters.** README and `local-setup.md` say signup needs complete SMTP settings and a matching HTTPS web origin, and the documented local test path seeds owner rows directly in PostgreSQL. A first-time visitor cannot reach the vault without one of those. | Provide an explicit first-owner bootstrap for operators (one-time setup token or an admin command; disabled once an owner exists), and a development mail transport (console or a local catcher such as Mailpit) enabled only by a development profile. Keep mandatory verification for hosted-style installs. Add "first vault in 10 minutes without editing the database" to the M1 exit. |
| P2 | P1 | **No visible user value since 0.1.1.** The changelog is security hardening plus onboarding. That is correct sequencing, but nothing in it lets a person do one new thing. | Put 2–3 visible features in M2 (vault health report, policy rules check, CLI) so the next release is demonstrable. |
| P3 | P1 | **No daily-use loop.** Competitors win on autofill and sync. A vault without either is a store, not a manager. | Your own IDEA-005 (browser companion) is the right first step if it reads the page's rules and proposes policies *without* autofill. Autofill can follow once the extension trust boundary has its own ADR. |
| P4 | P1 | **Table-stakes gaps** a reviewer or evaluator will check first: second factor for the Manager login, passkeys, breach exposure check, password health report, import from other managers, CLI. | See the gap table in §5.3. Order by effort and by what the audience needs. |
| P5 | P1 | **Single-maintainer approval model.** The contract requires explicit maintainer chat approval before merging security-sensitive and feature PRs, with a dedicated coding agent producing most diffs. That gives control, but it makes the maintainer the throughput limit and the only reviewer. The project moved 351 files in about a week. Review depth cannot stay constant at that rate. | Add an *independent* review mechanism: a second human reviewer for the crypto/auth paths, periodic external review (already in M3), and a "diff budget" per PR. Schedule a freeze week per milestone for review and cleanup. |
| P6 | P2 | **The AI feature that ships is the weakest one.** The Account-settings explanation of a built-in policy could be static copy. The infrastructure around it (pinned destination, bounded output, reflection checks) is excellent, but users get little from it. | Do not expand it. Spend the same rigour on the proposal flow (IDEA-004) and the rules check (IDEA-001), which solve real stuck moments. |
| P7 | P2 | **Idea-catalog sprawl and an ecosystem dependency.** 24 ideas, three "selected". IDEA-009 (single-use access workflows) needs *services* to opt in, which Keynest cannot cause at its current size. IDEA-008 (distributed policy tool) needs a marketplace partner. | Keep IDEA-005 and IDEA-008. Reframe IDEA-009 as a locally verifiable demo with a reference service before approaching any partner. Archive ideas that depend on third-party adoption until there is a first integrator. |
| P8 | P2 | **No distribution.** The libraries are not on Maven Central, and the release is a source archive. For the integrator persona, that is the first barrier. | Decide on Central publication (it is already a reserved decision). Publish with an SBOM and a stated compatibility policy for the Seal envelope and policy schema. |

### 4.3 Assessment of the idea catalog

The catalog is unusually disciplined (standing constraints, rejected records kept, evaluation against five tests). The ranking mostly agrees with this review:

- **Strongest, and already ranked high:** IDEA-001 rules check, IDEA-002 impact preview, IDEA-004 text-to-policy, IDEA-005 companion, IDEA-020 credential kinds, IDEA-021 factor separation, IDEA-022 length-and-blocklist policy.
- **Underrated:** IDEA-014 *CI policy check* is marked medium and "hold". For developer and integrator audiences it is cheap (the libraries already exist) and it reaches users where they already work. I would promote it.
- **Overrated or premature:** IDEA-009/010/011/012/019/024 depend on service opt-in. IDEA-016 (read-only agent status) is low value.
- **Missing from the catalog** (all appear in competitor products, see §5): vault-wide health report, breach exposure check, CLI with scoped tokens, TOTP separate from passwords as a first-class kind with its own storage rule, FIDO credential exchange (CXF) import/export, SSH key storage, secure sharing/expiring links, emergency access.

---

## 5. Competitor landscape

### 5.1 What each vendor ships (2026)

| Vendor | Agent / AI-agent access | Other AI features | Notable table-stakes features |
| --- | --- | --- | --- |
| **1Password** | "1Password for Agents" (Oct 22, 2026) lets personal AI agents sign in without seeing the password; user approves requests. Secure Agentic Autofill (Oct 2025, Browserbase). Unified Access (Mar 2026) discovers, secures and audits human, machine and agent access; scoped runtime credentials announced for later in the year. July 2026 integration with Claude. Stated position: raw credentials do not go over MCP. | Agent governance and audit. | Credential Exchange support stated for early 2026. |
| **Bitwarden** | Open-source MCP server (local-first). **Agent Access SDK**, described as an open standard for agents talking to password managers. **Privileged Controls**: time-bound leases and automated rotation (private preview). | **Access Intelligence** (enterprise risk reports and guided remediation). | Passkeys including Windows 11 login, SSH agent, share-by-link, CXP on iOS 26, ISO 27001. |
| **Google Password Manager** | Gemini "auto browse" can use the manager to sign in with permission. | Chrome auto-changes compromised passwords on supported sites. Gemini "Change it for me" for weak/reused passwords is in Canary and failed in press testing (Aug 2026). Passkey auto-upgrade tests. | Free, built into Chrome/Android. Does not sync changes to external managers. |
| **Keeper** | Agent Kit (Apr 2026) for Claude Code, Cursor, Codex and Copilot. Secrets Manager MCP integration. Workflow approvals extended to AI agents. Endpoint agent governance policies (Jul 2026). Just-in-time, ephemeral credentials. | **KeeperAI**: real-time threat detection in privileged sessions, extended to anomalous agent activity. | Enterprise PAM focus. |
| **Proton Pass** | **Access tokens / PATs** in the CLI for scripts and agents: granular permissions, time limits, audit logs. | **Sentinel** (AI plus human analysis of login risk); separate Lumo assistant. | Aliases (SimpleLogin), dark-web monitoring, SSH agent, passkeys, clipboard auto-clear, folders and URL matching. |
| **Dashlane** | **MCP server for audit-log access.** | **Omnix AI Advisor**: natural-language assistant over credential-risk telemetry, beta June 2026, GA planned fall 2026, zero-knowledge claims. **AI Scam Protection** (Feb 2026). | Credential Exchange import, CLI, SIEM integrations, risk assessment. |
| **NordPass** | No agent product found. | No notable AI feature found. | Data Breach Scanner (incl. malware logs), Email and Identity Masking, passkeys, built-in authenticator, XChaCha20, Argon2id, imports from most competitors. |
| **LastPass** | No agent-credential product found; SaaS Monitoring/Protect discovers unapproved apps and AI tools. | A "Smart Scanner" import feature in early access (details not verified). | Passkeys, dark-web monitoring. |
| **Zoho Vault** | None found. | None in Vault itself found (Zia is across the Zoho suite). | Desktop app (Apr 2026), accessibility controls, access-control workflows, SSO/MFA bundle, low price. |
| **RoboForm** | None found. | None found. | Classic autofill, aggressive pricing. |

### 5.2 What the landscape implies

1. **Agent credential brokering has converged on one pattern:** human-approved, scoped, time-limited access where the model never sees the secret. 1Password, Bitwarden, Keeper and Proton all ship a version. This validates ADR-0020's direction and removes "leases" as a unique claim. It is still worth building, but standards-aligned and small.
2. **Vendor AI is mostly advisory or telemetry-driven**, and almost all of it runs in the vendor's cloud (Omnix Advisor, Sentinel, KeeperAI). A fully self-hosted, bring-your-own-model, no-operator-visibility posture is a real differentiator for the self-hoster persona.
3. **Automated password change is being pushed by the biggest player, with mixed results** (Google: auto-change works on supported sites for compromised passwords; the Gemini-driven version for weak and reused passwords failed in press testing). A deterministic, human-in-the-loop *assisted* flow (policy-compliant generation plus the right change-password URL) is a credible alternative, and the shared Apple/1Password-supported dataset already has those URLs (§5.4).
4. **I found no product that treats the password policy itself as portable data.** Competitors generate against a site's rules, and the shared quirks dataset stores those rules as opaque entries. Enterprise plans let administrators constrain generator and master-password settings, but I found none that lets a user or integrator author, version, diff, test and embed a policy, or that explains where a site's rules disagree with NIST SP 800-63B-4 (no composition rules, no forced rotation, long passwords, blocklist). Keynest's policy schema, validator, generator and explainer are exactly the parts needed.
5. **Interoperability standards matured in 2026.** The FIDO Credential Exchange Format reached Proposed Standard in March 2026 with Apple, 1Password, Bitwarden and Dashlane involved. Supporting it makes leaving Keynest easy, which is also a trust signal.

### 5.3 Feature gap table (for a "solid, real-world option")

| Capability | Who ships it | Keynest today | Recommendation |
| --- | --- | --- | --- |
| Second factor for the Manager login (TOTP, recovery codes) | All | None | **Promote** from Phase 11 to M2. Passkey sign-in later. |
| Password health report (weak, reused, old, expired) | NordPass, Proton, Bitwarden, Dashlane | Expiry views only | **M2, no AI.** Reuse detection needs a keyed password-derived value, so it needs a short ADR (what is stored, T07 impact). |
| Breach exposure check | NordPass, Proton, LastPass, Bitwarden | None | M3, opt-in, range-query model so no full hash leaves. Egress ADR. |
| Passkey storage | Most | None | Defer. Recommend a "passkey-aware" item kind and CXF round-trip first. |
| CLI with scoped tokens, secret injection | Proton, Keeper, Bitwarden, Dashlane | None | **M3 (or M2 if capacity).** See §5.4 and the ADR-0020 note. |
| Import / export with other managers | All | Native `.keynest` and a verified Bitwarden path | Add CXF; keep CSV importers narrow. |
| SSH key storage and agent | Bitwarden, Proton | None | Candidate after credential kinds exist. |
| Autofill / extension | All | None | Companion first, autofill after its own ADR. |
| Secure sharing / emergency access | Most | None | Not before key custody and teams (Phase 8). |
| Email aliases / masking | Proton, NordPass | None | Out of scope. |
| Browser/mobile apps | All | Web only | Out of scope until companion proves demand. |

### 5.4 Reusable external assets

- **Apple's `password-manager-resources`** (shared by several managers) holds per-site password rules in the Password Rules language (also the `passwordrules` HTML attribute), change-password URLs and shared-credential groupings. Importing it as policy packs (IDEA-013), exporting Keynest policies to that language and using the change-password URLs for guided rotation gives Keynest a free dataset and instant interoperability. Check its license before bundling.
- **FIDO CXF / CXP** (Proposed Standard, March 2026) for portable export.
- **NIST SP 800-63B-4** already referenced in the catalog: ship a "length and blocklist" preset (IDEA-022) so users can see the difference between legacy composition rules and current guidance.
- **Key custody:** the unseal-at-boot pattern known from other secret stores (operator supplies the unlock secret at startup, so no usable key sits in the database or on disk) fits a self-hosted audience and needs no client-side cryptography. Evaluate it in the Phase 8 ADR as an alternative to going straight to a cloud KMS.

---

## 6. AI integration map

### 6.1 Constraint reminder

These stay fixed (roadmap §1, ADR-0019/0020, catalog constraints): AI is optional; the model never grants permission; BYOK ephemeral credentials; no vault plaintext, keys or session bearers in any prompt; the end user confirms every change.

### 6.2 Opportunities, ranked

| Rank | Idea | What the model sees | Deterministic core | Why it is distinctive | Dependency |
| --- | --- | --- | --- | --- | --- |
| 1 | **Policy copilot.** Text, or rules pasted/read from a site, becomes a candidate policy (IDEA-004). Output must parse as Keynest policy JSON and also as Password Rules language. The user sees a diff. | The pasted rules text and the current policy fields | Schema validation, policy evaluation, generator/validator invariant | Shared site rules are opaque data in other managers. Here a proposal is validated by two independent parsers before any human sees it. | ADR-0019 implementation, proposal/apply contract |
| 2 | **Rules-conflict explainer.** "This site forbids long passwords and requires symbols; current NIST guidance says the opposite. Here is what you lose and the strongest policy it accepts." (IDEA-001/002) | Rule fields only | Compare against the length-and-blocklist preset, compute accepted space | Education at the moment of friction; no vendor product I found does this | NIST preset (IDEA-022) |
| 3 | **Assisted rotation runbook.** Keynest opens the correct change-password URL, generates a policy-compliant password, tracks the rotation state; a model may *draft steps* for an unusual flow. Keynest executes nothing remotely. | Domain and rule text, no secrets | Policy generation, rotation state machine, existing guided-rotation UI | A predictable human-in-the-loop alternative to automation that Google's Gemini test did not complete in press testing | Change-password URL dataset |
| 4 | **Local-first vault health analyst.** Health scores are computed locally from non-secret features (age, reuse count, credential kind, policy class). A model, preferably local, explains and prioritises. | Aggregated features only, never labels or URLs | The health report itself | Enterprise vendors offer this in their cloud. Self-hosted, local-model, operator-blind is different | Health report, local-model adapter ADR |
| 5 | **Canary credentials for agents.** Honeytoken items whose use raises a sanitized event; model optionally explains the event. | Event codes, never values | Event generation | Agent monitoring exists at Keeper; I found no canary credentials. Treat as a hypothesis. | ADR-0020 audit, agent surface |
| 6 | **Natural-language query over the redacted audit log.** "Which tokens were used last week outside business hours?" | Redacted events | Query execution is a typed filter chosen by the user | Dashlane exposes audit logs over MCP, so only the self-hosted/local-model angle is new | Durable audit (M2) |
| 7 | **CI policy check** (IDEA-014). No model needed; AI only explains violations. | None, or violation codes | Policy library | Developer reach at low cost | Library publication |
| 8 | **Local paste guard** (IDEA-023). Detect secret-shaped strings pasted into chat boxes, offer to store and rotate. | Nothing leaves the browser | Local pattern and entropy rules | Addresses a real leak path described in the catalog | Companion |
| 9 | **Agent access** (CLI/PAT, MCP). Standards-aligned and small. | Metadata and status only | Authorization and operation execution | Table stakes | See §6.3 |

### 6.3 Agent access, restated

- ADR-0020 defers scoped personal access tokens in favour of MCP plus OAuth. Competitor evidence (Proton's CLI tokens, Keeper's CLI-based Agent Kit) suggests that for *developers and CI*, a CLI with scoped, expiring tokens is the shorter path. I recommend amending ADR-0020: ship a minimal `keynest run` and token model first (read-only, time-limited, revocable, audited, no secret ever printed), and keep MCP/OAuth for the agent-client case where interoperability matters.
- Correct my own earlier suggestion where needed: no agent tool should generate or validate real candidate passwords (ADR-0020 already forbids this).
- Align with open standards before designing a Keynest-specific protocol (the Agent Access SDK is the obvious candidate to evaluate). Do not claim uniqueness for leases.

### 6.4 What not to build

Keep the catalog's rejected list (model approves rules, model fills password fields, chat on the vault, server fetches user URLs, Keynest logs in to non-opted-in sites). Add: **automated password change by an agent** (press coverage of Google's experiment lists the risks: changing the wrong account, and sites that need a one-time code or security key), and **stored provider keys** until a custody ADR exists.

---

## 7. Recommendations and sequencing

1. **M1 closeout (small):** decide wire-or-park for cookie transport (E1), first-owner bootstrap and dev mail transport (P1), targeted-lockout mitigation (E2), aggregate hashing admission (E7), widen ArchUnit and run the formatter over the tree (E4), time-box the CI-reliability investigation (E9).
2. **M2 "Trust and adoption":** keyring and rotation drill (Phase 8), shared limiter and durable audit (E3), TOTP for the Manager login, vault health report, policy interoperability (Password Rules, change-password URLs, NIST preset), credential kinds with factor separation, library publication, policy-copilot first slice behind a flag, browser-companion *design*.
3. **M3 "Agent and developer access":** CLI with scoped tokens, then read-only MCP policy/status tools, then leases and approvals with durable audit, canary credentials, breach check (opt-in), CXF export, companion build; independent review before any default-on.
4. **M4:** 1.0 candidate criteria as in the roadmap, plus an outside tester's first-integration result.

**Success measures (proposed):** minutes from clone to first stored item; minutes from README to first library call by an outside developer; number of external consumers; policies authored or imported per active install; share of agent operations with zero plaintext secret in model context.

---

## 8. Decisions needed from the maintainer

1. **Positioning:** policy intelligence plus developer secrets, with agent access as a standards-aligned supporting feature.
2. **Hosted or self-hosted only** (this decides the weight of E3, TOTP, CSP and key custody).
3. **Cookie transport:** wire a slice or park it (E1).
4. **First-owner bootstrap** design and approval, since it is authentication-sensitive.
5. **Promote TOTP/recovery codes into M2.**
6. **Amend ADR-0020 to allow a scoped-token CLI before MCP/OAuth.**
7. **Unseal-at-boot** as an option in the key-custody ADR.
8. **Maven Central** and a compatibility policy.
9. **A second human reviewer** for crypto/auth changes.

---

## 9. Sources (vendor and standards pages, checked November 25 – December 2, 2026)

- 1Password: [for Agents (Oct 22, 2026)](https://1password.com/press/2026/october/1password-for-agents-trust-layer-personal-ai-agents), [personal agent integrations](https://1password.com/personal-ai-agent-integrations), [Unified Access (Mar 17, 2026)](https://1password.com/press/2026/mar/1password-unified-access), [Claude integration (Jul 16, 2026)](https://1password.com/press/2026/july/1password-for-claude), [Secure Agentic Autofill](https://1password.com/blog/closing-the-credential-risk-gap-for-browser-use-ai-agents), [where MCP fits](https://1password.com/blog/where-mcp-fits-and-where-it-doesnt)
- Bitwarden: [2026 enterprise and AI-assisted workflows](https://www.businesswire.com/news/home/20260114341558/en/), [ecosystem update](https://www.helpnetsecurity.com/2026/01/15/bitwarden-ecosystem-enhancements/), [2026 roundup (locale copy)](https://bitwarden.com/ja-jp/blog/bitwarden-2026-product-roundup/), [Agent Access SDK listing](https://bitwarden.com/it-it/blog/tag/product-updates/), [credential exchange](https://bitwarden.com/pt-br/blog/security-vendors-join-forces-to-make-passkeys-more-portable-for-everyone/)
- Google: [Gemini "Change it for me" in Canary](https://androidauthority.com/chrome-canary-gemini-change-bad-passwords-3698237), [coverage of the flag and auto browse](https://android.gadgethacks.com/news/chrome-gemini-password-change-feature-tested-in-canary-build/)
- Keeper: [endpoint agent governance (Jul 2026)](https://www.prnewswire.com/news-releases/keeper-security-extends-agentic-ai-governance-to-endpoint-privilege-manager-302819881.html), [Agent Kit (Apr 2026)](https://www.streetinsider.com/PRNewswire/Keeper+Security+Launches+Agent+Kit+to+Secure+AI-Driven+Developer+Workflows/26400207.html), [secure AI agents](https://www.keepersecurity.com/solutions/secure-ai-agents/), [KeeperAI](https://www.msspalert.com/news/keeperai-adds-real-time-threat-detection-to-privileged-access-management)
- Proton Pass: [spring/summer 2026 roadmap](https://proton.me/blog/pass-roadmap-spring-summer-2026), [feature review](https://www.security.org/password-manager/proton-pass/)
- NordPass: [review](https://cybernews.com/password-managers/nordpass-review/), [Identity Masking](https://menafn.com/1111849861/Nordpass-Launches-Identity-Masking-And-ID-Monitoring)
- Dashlane: [June 2026 update](https://www.dashlane.com/blog/june-2026-whats-new), [Omnix AI Advisor](https://www.helpnetsecurity.com/2026/03/19/dashlane-omnix-ai-advisor/), [AI tag index](https://www.dashlane.com/blog/tag/ai/)
- LastPass: [2026 capabilities](https://www.businesswire.com/news/home/20260428870491/en/), [newsroom](https://www.lastpass.com/company/newsroom/04e84ba1-160f-4718-96bf-6172b4dda9c2)
- Zoho Vault: [release notes](https://www.zoho.com/vault/release-notes.html), [blog](https://www.zoho.com/blog/vault/)
- Standards and shared data: [FIDO Credential Exchange Format (proposed standard, Mar 2026)](https://fidoalliance.org/specs/cx/cxf-v1.0-ps-errata-20260309.html), [Apple password-manager-resources](https://github.com/apple/password-manager-resources)
