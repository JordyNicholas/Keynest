# H7 source-reviewed Java static analysis

Roadmap M1 H7 / #315, focused slice #321. SpotBugs is a bytecode regression tool, not an independent security audit or proof of a secure deployment. Architecture, coverage and formatting gates remain separate requirements. Normal application/library builds do not activate this profile.

## Version, scope and baseline

SpotBugs Maven **4.10.5.0** runs in the explicit `static-analysis` profile, at **Max effort / Medium threshold** (priority 1 and 2 findings). This threshold was selected before inspecting output and is not lowered after results. The [official plugin goals](https://spotbugs.github.io/spotbugs-maven-plugin/spotbugs-mojo.html) and [upstream release history](https://github.com/spotbugs/spotbugs/releases) describe the tool; actual Java 21/25 execution is still required. The gate requires the reported engine version **4.10.5**. Priority is an analyzer heuristic, not a vulnerability severity rating. Lower-priority findings, test classes and defects the analyzer cannot model are outside this gate; no zero-defects claim follows.

**[verified]** Reporting source `6807de83a2fefb057139d7787115f272d583da2c` in [CI 46012783623](https://github.com/JordyNicholas/Keynest/actions/runs/46012783623) produced identical fingerprints on Java 21/25, with zero analysis errors/missing classes:

| Module | Analyzed production classes | Initial findings |
| --- | --- | --- |
| Policy | 14 | 2 |
| Generate | 1 | 0 |
| Seal | 4 | 0 |
| Manager | 166 | 48 |

The initial 50 consist of 11 exposed-reference reads, 27 retained-reference writes, six throwing-constructor notices, three broad-catch notices, one single-use-random heuristic, one monitor heuristic and one boxing roundtrip. Each was source-reviewed; reporting alone does not accept it.

The boxing expression in `VaultService.create` is changed from a primitive `14` branch to `Integer.valueOf(14)`, avoiding an unbox/rebox while retaining the 14-day default and supplied notification value. This is a small nonfunctional cleanup, not a password/expiry-policy change. Applying the already accepted formatter adopts that one touched file; token/literal comparison verifies the boxing expression is the only non-whitespace change. Existing create/export/restore metadata checks and full application tests remain required; no mirrored one-line test is added.

## Reviewed ownership and lifecycle cases

The remaining **49 instances / 48 fingerprints** are individually enumerated in `config/spotbugs-reviewed.json`. Each entry identifies module, exact class, exact method/field, type, priority, occurrence count and rationale, bound to SHA-256 of that class's source file (UTF-8 with universal newline normalization). Nested types bind to their containing source. There are no wildcard/category/module exclusions, suppressed analyzer detectors or missing-class allowances. Raw findings remain present in local XML and in gate counts; a passing gate means zero **unreviewed** findings, not zero findings.

| Rationale | Reviewed behavior and boundary |
| --- | --- |
| `managed-dependency` | Specific constructor fields retain Spring services, transaction collaborators, repositories, EntityManager or operator property beans. Their identity/lifecycle is container-owned; copying those objects would break transactions/configuration rather than establish a useful isolation boundary. These are not references supplied by HTTP callers. Exact members are listed, not every constructor or bean. |
| `mutable-policy-document` | `PasswordPolicyDocument` is an intentionally mutable Jackson/library configuration bean, with public setters and mutable Rules fields. Runtime `PasswordPolicy` constructs immutable list snapshots. Retain this existing public configuration API rather than silently changing it to immutable collections. |
| `operator-configuration-binding` | CORS/trusted-proxy JavaBean lists are installation configuration, not user-editable API data. Setter copies and existing ingress/CORS tests remain; default bean mutability is not claimed as an immutable contract. Changing configuration exposure requires re-review. |
| `managed-ciphertext-entity` | `VaultItem` is a mutable JPA entity with explicit ciphertext getter/setter/constructor ownership. Controllers return bounded views, not this entity or its array. The array contains the existing encrypted envelope; raw passwords are not stored in that field. This does not claim defensive-copy protection for arbitrary in-process callers. |
| `unmodifiable-stream-selection` | `VaultExportSelection` validates IDs then stores `stream().sorted().toList()`, an unmodifiable result; the account rules view's `aiProviders` is likewise a `stream().toList()` built by `AiCatalog` from server-side provider beans. The analyzer still reports the accessors. No caller list is retained. |
| `request-policy-transport` | Account Rules, Settings, CharacterSets and Converted are per-request/serialization DTOs. Effective policy construction snapshots lists into immutable `PasswordPolicy`; stored account policy is serialized under its existing lock. No immutable DTO API or adversarial in-process mutation guarantee is inferred. |
| `owner-metadata-transport` | Overview/SearchPage are owner-scoped response DTOs created from bounded queries. Their lists are not authorization/session state or persistent policy caches. Preserve the current transport contract without pretending the records enforce deep immutability. |
| `restore-ticket-transport` | Tickets expose preview entries; the producer's Preview snapshots lists. Single-use server Plan separately snapshots decisions and binds identity/session/credential/file state. Ticket list mutation is not an authorization path. |
| `startup-validation` | The named constructor warnings arise from rejecting invalid configuration or demo-key setup before serving. Manager does not load untrusted subclasses/plugins as a trust boundary. This is not a general finalizer-attack defense; new in-process extension boundaries need separate review. |
| `sanitized-failure-boundary` | The shared AI transport (`AiTransport`) preserves specific failure/timeout/interrupt handling before mapping other exceptions without secret diagnostics; export parsing preserves typed failures and clears owned buffers; portable-schema loading fails closed with a fixed startup error. These exact broad catches are deliberate, not a blanket catch-all recommendation. |
| `one-time-csprng-process-key` | Login admission uses SecureRandom once to create a fresh process-only HMAC key, then clears scratch bytes. This is intentional one-time cryptographic key generation, not repeated predictable `Random` seeding or vault-key reuse. |
| `shared-admission-monitor` | Attempt completion intentionally locks the same outer admission monitor used by begin, coordinating a private bounded map. Existing concurrency/release/expiry tests remain. Arbitrary adversarial Java code sharing the service monitor is outside the current server boundary, not a new distributed/fairness guarantee. |
| `transaction-scoped-keyring-lock` | `KeyringHolder.holdUntilTransactionCompletes` takes the keyring read lock when a vault write creates a data key and releases it from that transaction's `afterCompletion` callback, after commit or rollback. With the local (JDBC/JPA) transaction managers Keynest uses, that callback runs on the thread that took the lock, which the read lock requires; a transaction manager that completes on another thread would need re-review. It refuses to lock without active transaction synchronization, so no path returns with the lock and no release. The scheduled master key rotation takes the write lock only with a bounded `tryLock` and gives up with a fixed error, so a stuck writer cannot block vault writes forever. `KeyringHolderTest` covers commit, rollback, the missing-transaction refusal, the bounded wait and a nested read while an install waits. Shutdown clears the keyring after a bounded wait, so a lock that is never released cannot block it. This is not a general licence to hold locks across method boundaries. |

These are proposed reviewed exceptions until the maintainer approves this PR. They do not accept unrelated threat-model risks or excuse future uses of these classes. A source digest binds the reviewed file, not the entire call graph/deployment: new callers, caches, exports or extension boundaries still need security review. The exact-member inventory below and source locations make each proposed treatment reviewable.

## Enforcement and commands

From the repository root, with the supported JDK, Maven and Docker for existing PostgreSQL tests:

```bash
python3 scripts/java_formatting.py check
python3 -m unittest discover -s scripts/tests -p 'test_java_analysis.py'
mvn -B -Pcoverage,static-analysis clean test com.github.spotbugs:spotbugs-maven-plugin:spotbugs
python3 scripts/check_java_analysis.py
python3 scripts/verify_java_analysis.py
python3 scripts/check_java_coverage.py
```

SpotBugs reporting can return success with findings; **the Python gate is mandatory**. It reads every direct reactor module, requires compiled production classes and a bounded nonempty report, checks version/class/finding/error metadata and rejects missing classes or analyzer errors. New/changed findings, excess occurrence counts, missing former findings, duplicate/broad entries, unknown rationales and changed reviewed source all fail. Source edits, including formatting, require re-review/update of the affected digest or removal of obsolete exceptions; do not refresh hashes blindly. A new module without real analysis fails. `clean` prevents stale files from substituting for current output. No includes/excludes or skip properties are configured for analyzed production code.

Eight local Python test groups cover clean/exact-review success, new/changed/additional/stale findings, source edits, missing/empty/incomplete output, analyzer errors/missing dependencies, invalid/broad/duplicate review entries, an unreported reactor module and suppression of malformed payload diagnostics.

The real probe operates on committed HEAD in an owned detached temporary worktree. It compiles/analyzes an always-null dereference in the policy module, requires a real NP finding and rejection for that finding, then recompiles a repaired control and requires acceptance. Deleting the resulting report must fail. It uses the same review/inspection functions as the full gate; no defect is committed into application code or executed against a Vault. Maven/compiler output is captured without source/literal uploads. Timeouts terminate owned process trees before private-worktree cleanup; only actual CI OS/JDK execution is claimed.

CI retains all seven check names, formatter/probes, architecture tests, full tests/coverage floors, real PostgreSQL and both Compose/browser/consumer paths. Runtime/library dependencies, keys, envelopes, authentication, schema, profile defaults, pinned actions/read-only credentials and opt-in publication are retained. Raw analyzer XML remains local (may contain source/literal annotations); no new reporting service or raw-analysis artifact upload is added to the final workflow. The runtime/test dependency SBOM does not establish complete build-plugin transitive supply-chain coverage; plugin pins/upstream and actual execution were reviewed separately.

## Evidence and rollback

Final exact-source results, each probe outcome and explicit reviewed approval belong on #321/the PR. Local parser/unit checks are not a successful local Maven execution when plugin dependencies cannot resolve. A clean analyzer gate does not certify assertion quality, tenant isolation, cryptography, AI egress or production availability. H7/M1 exit and release decisions remain separate evidence checks.

Rollback removes the explicit profile, analysis-only CI steps, guard/tests/probe/review inventory and this guide. Revert the optional boxing cleanup/its formatting separately if desired. Preserve all prior application/formatting/architecture/coverage/scanner gates; no runtime-data migration is needed. Do not use rollback to imply that the reviewed behaviors or other security risks disappeared.

## Exact reviewed members

The inventory is generated here for readability from the committed entries; the JSON plus bound source is authoritative.

| Class | Type and member (field) | Count | Rationale |
| --- | --- | --- | --- |
| `dev.keynest.manager.ai.AiExplanationService` | `EI_EXPOSE_REP2`: `constructor (properties)` | 1 | `managed-dependency` |
| `dev.keynest.manager.ai.AiCatalog` | `EI_EXPOSE_REP2`: `constructor (properties)` | 1 | `operator-configuration-binding` |
| `dev.keynest.manager.ai.AiProviderCalls` | `EI_EXPOSE_REP2`: `constructor (saved)` | 1 | `managed-dependency` |
| `dev.keynest.manager.api.AgentAccountController` | `EI_EXPOSE_REP2`: `constructor (connections)` | 1 | `managed-dependency` |
| `dev.keynest.manager.api.AgentGateFilter` | `EI_EXPOSE_REP2`: `constructor (connections)` | 1 | `managed-dependency` |
| `dev.keynest.manager.api.AgentGateFilter` | `EI_EXPOSE_REP2`: `constructor (limits)` | 1 | `managed-dependency` |
| `dev.keynest.manager.api.AgentGateFilter` | `EI_EXPOSE_REP2`: `constructor (windows)` | 1 | `managed-dependency` |
| `dev.keynest.manager.api.AgentMcpController` | `EI_EXPOSE_REP2`: `constructor (connections)` | 1 | `managed-dependency` |
| `dev.keynest.manager.api.AgentOAuthController` | `EI_EXPOSE_REP2`: `constructor (connections)` | 1 | `managed-dependency` |
| `dev.keynest.manager.api.RateLimitFilter` | `CT_CONSTRUCTOR_THROW`: `constructor` | 1 | `startup-validation` |
| `dev.keynest.manager.api.RateLimitFilter` | `EI_EXPOSE_REP2`: `constructor (properties)` | 1 | `managed-dependency` |
| `dev.keynest.manager.api.SavedAiKeyController` | `EI_EXPOSE_REP2`: `constructor (confirmations)` | 1 | `managed-dependency` |
| `dev.keynest.manager.api.SavedAiKeyController` | `EI_EXPOSE_REP2`: `constructor (keys)` | 1 | `managed-dependency` |
| `dev.keynest.manager.api.SavedAiKeyController` | `EI_EXPOSE_REP2`: `constructor (secondFactors)` | 1 | `managed-dependency` |
| `dev.keynest.manager.api.SecondFactorController` | `EI_EXPOSE_REP2`: `constructor (secondFactors)` | 1 | `managed-dependency` |
| `dev.keynest.manager.api.VaultExportRequest` | `REC_CATCH_EXCEPTION`: `read` | 1 | `sanitized-failure-boundary` |
| `dev.keynest.manager.api.VaultRestoreController` | `EI_EXPOSE_REP2`: `constructor (plans)` | 1 | `managed-dependency` |
| `dev.keynest.manager.auth.AuthenticatedSessionResolver` | `EI_EXPOSE_REP2`: `constructor (source)` | 1 | `managed-dependency` |
| `dev.keynest.manager.auth.AuthService` | `CT_CONSTRUCTOR_THROW`: `constructor` | 1 | `startup-validation` |
| `dev.keynest.manager.auth.AuthService` | `EI_EXPOSE_REP2`: `constructor (em)` | 1 | `managed-dependency` |
| `dev.keynest.manager.auth.AuthService` | `EI_EXPOSE_REP2`: `constructor (sessions)` | 1 | `managed-dependency` |
| `dev.keynest.manager.auth.BrowserSessionTransactions` | `EI_EXPOSE_REP2`: `constructor (csrf)` | 1 | `managed-dependency` |
| `dev.keynest.manager.auth.BrowserSessionTransactions` | `EI_EXPOSE_REP2`: `constructor (em)` | 1 | `managed-dependency` |
| `dev.keynest.manager.auth.BrowserSessionTransactions` | `EI_EXPOSE_REP2`: `constructor (sessions)` | 1 | `managed-dependency` |
| `dev.keynest.manager.auth.ExpiredSessionCleanup` | `EI_EXPOSE_REP2`: `constructor (sessions)` | 1 | `managed-dependency` |
| `dev.keynest.manager.auth.LoginAttemptLimiter` | `CT_CONSTRUCTOR_THROW`: `constructor` | 2 | `startup-validation` |
| `dev.keynest.manager.auth.LoginAttemptLimiter` | `DMI_RANDOM_USED_ONLY_ONCE`: `constructor` | 1 | `one-time-csprng-process-key` |
| `dev.keynest.manager.auth.LoginAttemptLimiter$Attempt` | `USO_UNSAFE_OBJECT_SYNCHRONIZATION`: `complete (this$0)` | 1 | `shared-admission-monitor` |
| `dev.keynest.manager.auth.PasswordChangeService` | `EI_EXPOSE_REP2`: `constructor (browser)` | 1 | `managed-dependency` |
| `dev.keynest.manager.auth.PasswordChangeService` | `EI_EXPOSE_REP2`: `constructor (transactions)` | 1 | `managed-dependency` |
| `dev.keynest.manager.auth.BrowserSignInService` | `EI_EXPOSE_REP2`: `constructor (transactions)` | 1 | `managed-dependency` |
| `dev.keynest.manager.auth.OwnerSessionProof` | `EI_EXPOSE_REP2`: `constructor (source)` | 1 | `managed-dependency` |
| `dev.keynest.manager.auth.PasswordChangeTransactions` | `EI_EXPOSE_REP2`: `constructor (em)` | 1 | `managed-dependency` |
| `dev.keynest.manager.auth.PasswordChangeTransactions` | `EI_EXPOSE_REP2`: `constructor (sessions)` | 1 | `managed-dependency` |
| `dev.keynest.manager.auth.SessionRevocationTransactions` | `EI_EXPOSE_REP2`: `constructor (em)` | 1 | `managed-dependency` |
| `dev.keynest.manager.auth.SessionRevocationTransactions` | `EI_EXPOSE_REP2`: `constructor (sessions)` | 1 | `managed-dependency` |
| `dev.keynest.manager.config.CorsProperties` | `EI_EXPOSE_REP`: `getAllowedOrigins (allowedOrigins)` | 1 | `operator-configuration-binding` |
| `dev.keynest.manager.config.RateLimitProperties` | `EI_EXPOSE_REP`: `getTrustedProxies (trustedProxies)` | 1 | `operator-configuration-binding` |
| `dev.keynest.manager.config.KeyringProperties` | `EI_EXPOSE_REP`: `getRotation (rotation)` | 1 | `operator-configuration-binding` |
| `dev.keynest.manager.config.VaultKeyValidator` | `EI_EXPOSE_REP2`: `constructor (properties)` | 1 | `managed-dependency` |
| `dev.keynest.manager.keyring.KeyringHolder` | `UL_UNRELEASED_LOCK`: `holdUntilTransactionCompletes` | 1 | `transaction-scoped-keyring-lock` |
| `dev.keynest.manager.policy.AccountPasswordPolicyService$Rules` | `EI_EXPOSE_REP`: `bannedRegexes (bannedRegexes)` | 1 | `request-policy-transport` |
| `dev.keynest.manager.policy.AccountPasswordPolicyService$Rules` | `EI_EXPOSE_REP`: `bannedSubstrings (bannedSubstrings)` | 1 | `request-policy-transport` |
| `dev.keynest.manager.policy.AccountPasswordPolicyService$Rules` | `EI_EXPOSE_REP2`: `constructor (bannedRegexes)` | 1 | `request-policy-transport` |
| `dev.keynest.manager.policy.AccountPasswordPolicyService$Rules` | `EI_EXPOSE_REP2`: `constructor (bannedSubstrings)` | 1 | `request-policy-transport` |
| `dev.keynest.manager.policy.AccountPasswordPolicyService$CharacterSets` | `EI_EXPOSE_REP`: `allowed (allowed)` | 1 | `request-policy-transport` |
| `dev.keynest.manager.policy.AccountPasswordPolicyService$CharacterSets` | `EI_EXPOSE_REP`: `required (required)` | 1 | `request-policy-transport` |
| `dev.keynest.manager.policy.AccountPasswordPolicyService$CharacterSets` | `EI_EXPOSE_REP2`: `constructor (allowed)` | 1 | `request-policy-transport` |
| `dev.keynest.manager.policy.AccountPasswordPolicyService$CharacterSets` | `EI_EXPOSE_REP2`: `constructor (required)` | 1 | `request-policy-transport` |
| `dev.keynest.manager.policy.AccountPasswordPolicyService$Converted` | `EI_EXPOSE_REP`: `accountProblems (accountProblems)` | 1 | `request-policy-transport` |
| `dev.keynest.manager.policy.AccountPasswordPolicyService$Converted` | `EI_EXPOSE_REP`: `fromAccount (fromAccount)` | 1 | `request-policy-transport` |
| `dev.keynest.manager.policy.AccountPasswordPolicyService$Converted` | `EI_EXPOSE_REP`: `notCarried (notCarried)` | 1 | `request-policy-transport` |
| `dev.keynest.manager.policy.AccountPasswordPolicyService$Converted` | `EI_EXPOSE_REP`: `notKept (notKept)` | 1 | `request-policy-transport` |
| `dev.keynest.manager.policy.AccountPasswordPolicyService$Converted` | `EI_EXPOSE_REP`: `notes (notes)` | 1 | `request-policy-transport` |
| `dev.keynest.manager.policy.AccountPasswordPolicyService$Converted` | `EI_EXPOSE_REP2`: `constructor (accountProblems)` | 1 | `request-policy-transport` |
| `dev.keynest.manager.policy.AccountPasswordPolicyService$Converted` | `EI_EXPOSE_REP2`: `constructor (fromAccount)` | 1 | `request-policy-transport` |
| `dev.keynest.manager.policy.AccountPasswordPolicyService$Converted` | `EI_EXPOSE_REP2`: `constructor (notCarried)` | 1 | `request-policy-transport` |
| `dev.keynest.manager.policy.AccountPasswordPolicyService$Converted` | `EI_EXPOSE_REP2`: `constructor (notKept)` | 1 | `request-policy-transport` |
| `dev.keynest.manager.policy.AccountPasswordPolicyService$Converted` | `EI_EXPOSE_REP2`: `constructor (notes)` | 1 | `request-policy-transport` |
| `dev.keynest.manager.policy.AccountPasswordPolicyService$Settings` | `EI_EXPOSE_REP`: `bannedSubstrings (bannedSubstrings)` | 1 | `request-policy-transport` |
| `dev.keynest.manager.policy.AccountPasswordPolicyService$Settings` | `EI_EXPOSE_REP2`: `constructor (bannedSubstrings)` | 1 | `request-policy-transport` |
| `dev.keynest.manager.policy.AccountPasswordPolicyService$View` | `EI_EXPOSE_REP`: `aiProviders (aiProviders)` | 1 | `unmodifiable-stream-selection` |
| `dev.keynest.manager.policy.AccountPasswordPolicyService$View` | `EI_EXPOSE_REP2`: `constructor (aiProviders)` | 1 | `unmodifiable-stream-selection` |
| `dev.keynest.manager.security.SecurityEventLogger` | `EI_EXPOSE_REP2`: `constructor (store)` | 1 | `managed-dependency` |
| `dev.keynest.manager.tools.ToolsController` | `CT_CONSTRUCTOR_THROW`: `constructor` | 1 | `startup-validation` |
| `dev.keynest.manager.tools.ToolsController` | `EI_EXPOSE_REP2`: `constructor (demoProperties)` | 1 | `managed-dependency` |
| `dev.keynest.manager.vault.VaultController` | `EI_EXPOSE_REP2`: `constructor (vaultService)` | 1 | `managed-dependency` |
| `dev.keynest.manager.vault.VaultDataKeyReseal` | `EI_EXPOSE_REP2`: `constructor (savedAiKeys)` | 1 | `managed-dependency` |
| `dev.keynest.manager.vault.VaultExportSelection` | `EI_EXPOSE_REP`: `ids (ids)` | 1 | `unmodifiable-stream-selection` |
| `dev.keynest.manager.vault.VaultExportSnapshots` | `EI_EXPOSE_REP2`: `constructor (em)` | 1 | `managed-dependency` |
| `dev.keynest.manager.vault.VaultExportSnapshots` | `EI_EXPOSE_REP2`: `constructor (vault)` | 1 | `managed-dependency` |
| `dev.keynest.manager.vault.VaultItem` | `EI_EXPOSE_REP`: `getEnvelopeBytes (envelopeBytes)` | 1 | `managed-ciphertext-entity` |
| `dev.keynest.manager.vault.VaultItem` | `EI_EXPOSE_REP2`: `constructor (envelopeBytes)` | 1 | `managed-ciphertext-entity` |
| `dev.keynest.manager.vault.VaultItem` | `EI_EXPOSE_REP2`: `setEnvelopeBytes (envelopeBytes)` | 1 | `managed-ciphertext-entity` |
| `dev.keynest.manager.vault.VaultMetadataQueries` | `EI_EXPOSE_REP2`: `constructor (em)` | 1 | `managed-dependency` |
| `dev.keynest.manager.vault.VaultQueryService$Overview` | `EI_EXPOSE_REP`: `attention (attention)` | 1 | `owner-metadata-transport` |
| `dev.keynest.manager.vault.VaultQueryService$Overview` | `EI_EXPOSE_REP`: `recent (recent)` | 1 | `owner-metadata-transport` |
| `dev.keynest.manager.vault.VaultQueryService$Overview` | `EI_EXPOSE_REP2`: `constructor (attention)` | 1 | `owner-metadata-transport` |
| `dev.keynest.manager.vault.VaultQueryService$Overview` | `EI_EXPOSE_REP2`: `constructor (recent)` | 1 | `owner-metadata-transport` |
| `dev.keynest.manager.vault.VaultQueryService$SearchPage` | `EI_EXPOSE_REP`: `items (items)` | 1 | `owner-metadata-transport` |
| `dev.keynest.manager.vault.VaultQueryService$SearchPage` | `EI_EXPOSE_REP2`: `constructor (items)` | 1 | `owner-metadata-transport` |
| `dev.keynest.manager.vault.VaultRestorePlans$Ticket` | `EI_EXPOSE_REP`: `entries (entries)` | 1 | `restore-ticket-transport` |
| `dev.keynest.manager.vault.VaultRestorePlans$Ticket` | `EI_EXPOSE_REP2`: `constructor (entries)` | 1 | `restore-ticket-transport` |
| `dev.keynest.manager.vault.VaultRestoreService` | `EI_EXPOSE_REP2`: `constructor (em)` | 1 | `managed-dependency` |
| `dev.keynest.manager.vault.VaultRestoreService` | `EI_EXPOSE_REP2`: `constructor (vault)` | 1 | `managed-dependency` |
| `dev.keynest.manager.vault.VaultSealMigrator` | `EI_EXPOSE_REP2`: `constructor (savedAiKeys)` | 1 | `managed-dependency` |
| `dev.keynest.manager.api.RunTokenController` | `EI_EXPOSE_REP2`: `constructor (secondFactors)` | 1 | `managed-dependency` |
| `dev.keynest.manager.auth.PasswordChangeTransactions` | `EI_EXPOSE_REP2`: `constructor (runTokens)` | 1 | `managed-dependency` |
| `dev.keynest.manager.auth.SessionRevocationTransactions` | `EI_EXPOSE_REP2`: `constructor (runTokens)` | 1 | `managed-dependency` |
| `dev.keynest.manager.vault.VaultDataKeyReseal` | `EI_EXPOSE_REP2`: `constructor (runTokens)` | 1 | `managed-dependency` |
| `dev.keynest.manager.vault.VaultSealMigrator` | `EI_EXPOSE_REP2`: `constructor (runTokens)` | 1 | `managed-dependency` |
| `dev.keynest.manager.vault.VaultService` | `CT_CONSTRUCTOR_THROW`: `constructor` | 1 | `startup-validation` |
| `dev.keynest.manager.vault.export.PortableVaultFormat` | `REC_CATCH_EXCEPTION`: `loadSchema` | 1 | `sanitized-failure-boundary` |
| `dev.keynest.policy.schema.PasswordPolicyDocument` | `EI_EXPOSE_REP`: `appliesTo (appliesTo)` | 1 | `mutable-policy-document` |
| `dev.keynest.policy.schema.PasswordPolicyDocument` | `EI_EXPOSE_REP2`: `setAppliesTo (appliesTo)` | 1 | `mutable-policy-document` |

## Activation foundation source review (#336)

The two existing `AuthService` constructor findings still retain the Spring-managed EntityManager/session repository references; constructor ownership and dependency handling are unchanged. Retiring direct signup and checking account eligibility does not add an exposed mutable value or suppress another finding. Only that reviewed source digest is refreshed after formatting; existing fingerprints, counts, threshold and rationale remain enforced. Real analyzer/CI evidence belongs to the implementation PR.

## Verification use-case source review (#343)

The two `AccountVerificationTransactions` constructor findings retain the Spring-managed EntityManager/session repository references so owner/session refresh and JDBC proof consumption share the real account transaction. They are not caller-owned collections, raw secrets or public getters; copying/replacing the managed proxies would break that ownership. Both exact fingerprints use `managed-dependency`, bound to the reviewed source digest. `AuthService` retains its same two constructor findings; its updated digest covers owner-ordered logout and package-scoped token extraction without changing dependency custody. No analyzer severity, threshold, existing fingerprint or general exclusion is weakened.

## Verification transport source review (#360)

`AccountVerificationTransactions` still retains the same Spring-managed EntityManager and session repository in its constructor. The new typed transaction methods preserve owner-first locking and refresh the persisted session before each exact transport/expiry check; they add no mutable dependency exposure or caller-owned collection. Those same two exact `EI_EXPOSE_REP2` findings keep their original count and `managed-dependency` rationale. Only the reviewed source digest is updated after formatting. No category suppression, threshold change or new exception is introduced; final-source analyzer output must match the unchanged inventory.

## Typed owner proof source review (#372)

`OwnerSessionProof` retains the exact Spring-managed DataSource in its private final constructor field so fresh reads and final transaction checks use the configured transaction-aware pool. It is never returned, serialized or supplied by an HTTP caller; a defensive copy would not preserve that managed identity. Direct binding and DataSourceUtils connection release preserve reviewed parameter privacy and connection custody. Its one exact `EI_EXPOSE_REP2` constructor/source finding is bound to the formatted source under `managed-dependency`. `SessionRevocationTransactions` retains the same EntityManager/session repository custody; its two original constructor findings are re-reviewed with an updated source digest. The typed methods do not expose those references. Manager inventory is 237 classes / 54 reviewed findings; no detector, severity, threshold or wildcard exclusion is changed. Exact-source execution evidence belongs on the PR.

## Browser password replacement source review (#374)

`BrowserSessionTransactions` retains the same private final Spring-managed CSRF state, EntityManager and session repository. Its three exact constructor findings preserve their counts and managed-dependency rationale; the formatted source digest is re-reviewed for shared committed-grant custody and rotation. `PasswordChangeService` retains its existing private final transactions collaborator and adds one exact constructor/browser retained-reference finding for the container-owned browser transaction service. Neither dependency is returned/serialized or selected by an HTTP caller; copying them would break transaction/container identity. The private admission callback is created only by the two service methods. The existing transactions finding and new browser finding use managed-dependency, bound to the re-reviewed formatted source. No dependency getter, wildcard exclusion, detector suppression or threshold change is introduced. The analyzer also newly reports the unchanged BrowserSignInService constructor/transactions reference after its collaborator gains the replacement path. That private final Spring-managed service is not returned or request-selected; its exact finding is separately re-reviewed against the unchanged source under managed-dependency. Manager inventory is 237 classes / 56 reviewed findings; exact-source analysis and CI remain required.

## Typed owner verification source review (#378)

`AccountVerificationTransactions` retains the same private final Spring-managed EntityManager and session repository. Its two exact constructor `EI_EXPOSE_REP2` findings keep their count and `managed-dependency` rationale. The fresh writable-isolation guard uses the transaction-owned Hibernate connection only to check actual isolation; it does not return or retain it. Owner/session refreshes and the additional eligibility check do not expose new references. Only the reviewed formatted source digest changes. The real analyzer reports 237 Manager classes / 56 source-reviewed findings / zero unreviewed; no detector, threshold, severity, fingerprint or exclusion is changed. Final-source execution evidence belongs on the PR.

## Typed native export source review (#380)

`OwnerSessionProof` keeps its single private final managed DataSource reference; extracting the existing fresh read for immediate credential-version comparisons does not expose the pool or connection. `VaultExportSnapshots` retains the same managed EntityManager and VaultService constructor references; UUID readers and synchronous payload custody do not return those dependencies. Their same exact constructor findings retain the original counts and `managed-dependency` rationale. `AccountPasswordPolicyService$Rules` retains the same four request-policy transport list findings: the new UUID inspection overload changes no record field, getter or ownership. The three formatted source digests are refreshed after reviewing these changes. The real analyzer reports 239 Manager classes / 56 source-reviewed findings / zero unreviewed findings, with no new exception, detector/severity/threshold change or wildcard exclusion.

`PasswordHashingService` (#395) is now `final` and no longer reports `CT_CONSTRUCTOR_THROW`; its reviewed entry was removed rather than widened when a second constructor was added.

## Scheduled master key rotation source review (ADR-0026 §3)

`KeyringHolder` is new. Its one `UL_UNRELEASED_LOCK` finding is the intended transaction-scoped read lock described under `transaction-scoped-keyring-lock`: a vault write that creates a data key keeps the keyring it wrapped that key under until its transaction ends, so the scheduled rotation never swaps the keyring under an uncommitted wrap. `KeyringProperties` gains the nested `Rotation` configuration bean; its new `getRotation` accessor is the same installation-configuration binding as the existing cache and migration accessors. `VaultKeyValidator` adds the rotation cron check and keeps its two constructor findings. `VaultDataKeyResealScheduler` now takes the shared keyring job lock and keeps its one constructor finding. The three changed source digests were refreshed after reviewing these changes. No detector, severity, threshold or wildcard exclusion is changed.

## Compromise procedure source review (ADR-0026 §3)

`KeyringProperties` gains the `compromise` setting, a plain string with the same getter and setter as the other code actions, and keeps its findings. `VaultKeyValidator` counts it as one more code action, checks that it is `request` or a code, and keeps its two constructor findings. The two changed source digests were refreshed after reviewing these changes. The keyring classes that changed (`MasterKey`, `KeyringFile`, `KeyringOperations`, `KeyringCodes`, `KeyringConfiguration`) have no reviewed findings and report none. No detector, severity, threshold or wildcard exclusion is changed.

## Shared restore plans source review (ADR-0027 §4)

`VaultRestorePlans` now keeps plans in the database instead of process memory, so it holds a `JdbcTemplate` and a `TransactionTemplate`. Because of that, the analyzer now reports `VaultRestoreController` keeping the container-owned plans service in its private final constructor field. That service is never returned, serialized or chosen by an HTTP caller, so its one exact `EI_EXPOSE_REP2` finding uses `managed-dependency`. The `VaultRestorePlans$Ticket` findings are unchanged and their source digest was refreshed after review. `RestorePlanMaintenance` reports no findings. No detector, severity, threshold or wildcard exclusion is changed.

## Durable security events source review (ADR-0027 §7)

`SecurityEventLogger` now also hands each event to the new `SecurityEventStore`, so the analyzer reports the logger keeping the container-owned store in its private final constructor field. The store is never returned, serialized or chosen by an HTTP caller, so its one exact `EI_EXPOSE_REP2` finding is reviewed as `managed-dependency`. `SecurityEventStore` and `SecurityEventRetention` are `final`, so neither reports `CT_CONSTRUCTOR_THROW`. `SecurityEvent` returns its counts through an explicit accessor that wraps the already unmodifiable map, so no `EI_EXPOSE_REP` finding is reviewed for it. No detector, severity, threshold, rationale or wildcard exclusion is changed.

## Second factor source review (ADR-0029 §1)

`AuthService` and `BrowserSessionTransactions` now take the container-owned `SecondFactorService` in a single constructor and refuse to start without it, so sign-in cannot quietly skip the second-factor check when wiring is missing. `BrowserSessionTransactions` is `final` and reports nothing new. `AuthService` has transactional methods and stays proxiable, so its one new `CT_CONSTRUCTOR_THROW` finding is that wiring check and is reviewed as `startup-validation`; its two constructor field findings are unchanged. `SecondFactorController` keeps the container-owned `SecondFactorService` in a private final constructor field. The service is never returned, serialized or chosen by an HTTP caller, so its one exact `EI_EXPOSE_REP2` finding is reviewed as `managed-dependency`. `SecondFactorStore` and `SecondFactorSecrets` are `final`, so neither reports `CT_CONSTRUCTOR_THROW`. `PasswordChangeTransactions`, `SessionRevocationTransactions` and `BrowserSessionTransactions` also end open second-factor challenges when they end sessions, `SecurityEventLogger` gains the second-factor actions, and `VaultSealMigration`, `VaultSealMigrator` and `VaultDataKeyReseal` move second-factor secrets with the rest of a user's sealed data; none of these changes the fields behind their reviewed findings, and their source digests were refreshed after review. No detector, severity, threshold, rationale or wildcard exclusion is changed.

## Browser second factor source review (ADR-0029 build step 2)

`BrowserSessionTransactions` now issues a browser-route challenge instead of a session when the account has a second factor (renewing the sign-in bootstrap through `BrowserCsrfState` for the challenge's five minutes, and holding that lifetime in a `static final` constant), and finishes the code step in its own transaction (the challenge, the bootstrap and the session together). `BrowserSignInService` passes the challenge answer through instead of turning it into `503`. `SecondFactorController` only changes the default of `keynest.second-factor.setup-enabled` to `true`. None of the three adds or changes a constructor field, so their reviewed `EI_EXPOSE_REP2` findings (container-owned dependencies kept in private final fields, `managed-dependency`) are unchanged, and their source digests were refreshed after this review. The new `SecondFactorRequired` and `BootstrapSpent` exceptions report nothing; the first keeps its challenge as a `transient` field and is never serialized. No detector, severity, threshold, rationale or wildcard exclusion is changed.

## Account policy conversion source review (ADR-0030 build step 2)

`AccountPasswordPolicyService` gains three request and response records that carry lists: `Settings` (the optional `bannedSubstrings` of the length and blocklist preset), `CharacterSets` (the `allowed` set and `required` groups) and `Converted` (the conversion route's `notCarried`, `notes`, `fromAccount`, `notKept` and `accountProblems`). Each reports one `EI_EXPOSE_REP` per list accessor and one `EI_EXPOSE_REP2` per list constructor argument, reviewed under `request-policy-transport`: they live for one request or one serialization, `CharacterSets` is read through the schema-checked loader into an immutable `CharacterRules`, and preset strings are copied into the immutable `PasswordPolicy` before storing. `Rules` gains `characterSets` and `maxConsecutive` with no new list field, so it keeps its four findings. `VaultExportSnapshots` adds a static helper that removes fields from a tree it built itself, and keeps its two `managed-dependency` findings. The source digests of both files are refreshed after this review. The real analyzer reports 495 Manager classes / 98 source-reviewed findings / zero unreviewed findings, with no detector, threshold, severity or exclusion change.

## Site rules on Vault items source review (ADR-0030 §3)

`SiteRulesCatalog` and `SiteRulesController` are new. The catalog reads and checks the bundled site lists when the API starts and refuses to start on a changed or unreadable copy; it is `final`, so its throwing constructors report no `CT_CONSTRUCTOR_THROW`. The controller's `Lookup` answer copies its `notKept` list with `List.copyOf`, so it reports no exposed reference. `ItemPasswordPolicies` reports nothing. `AccountPasswordPolicyService`, `VaultService`, `VaultExportSnapshots` and `VaultHealthService` changed to resolve each item's rules from its website; their findings, counts and rationales are the same, and only their reviewed source digests were refreshed after reviewing the changes. No new reviewed finding, rationale, threshold change or exclusion is added.

## Common passwords file source review (ADR-0030 §9 question 3)

`CommonPasswords` and `PasswordChecks` are new and `final`, and report nothing. `ToolsController`, `VaultService` and `VaultHealthService` now check passwords through `PasswordChecks`, a container-owned collaborator kept in a private final field; their findings, counts and rationales are unchanged, and only their reviewed source digests were refreshed after reviewing the changes. No new reviewed finding, rationale, threshold change or exclusion is added.

## Saved AI provider keys source review (ADR-0041 build step 1)

`AiProviderCalls`, `SavedAiKeyController`, `VaultDataKeyReseal` and `VaultSealMigrator` keep container-owned services (`SavedAiKeys`, and for the controller also `AiKeyConfirmations` and `SecondFactorService`) in private final constructor fields. None is returned, serialized or chosen by an HTTP caller, so their six new `EI_EXPOSE_REP2` findings use `managed-dependency`. `SavedAiKeyStore`, `SavedAiKeySecrets` and `AiKeyConfirmations` are `final` and report nothing. `AuthService`, `BrowserSessionTransactions`, `SecurityEventLogger`, `AiExplanationService` and `AiRulesSuggestionService` keep their findings; their source digests were refreshed after reviewing the saved-key changes in them.

## Run tokens source review (ADR-0043 build step 1)

`PasswordChangeTransactions`, `SessionRevocationTransactions`, `VaultDataKeyReseal` and `VaultSealMigrator` keep the container-owned `RunTokens` service in private final constructor fields, so that a password change or a sign-out ends the owner's tokens in its own transaction and a key change moves what they cover. `RunTokenController` keeps the container-owned `SecondFactorService`. None is returned, serialized or chosen by an HTTP caller, so their five new `EI_EXPOSE_REP2` findings use `managed-dependency`. The records that carry opened secrets copy their collections and report nothing. `BrowserSessionTransactions` and `SecurityEventLogger` keep their findings; their source digests were refreshed after reviewing the run token changes in them.

## Read-only agent tools source review (ADR-0044 build step 1)

`AgentAccountController`, `AgentGateFilter`, `AgentMcpController` and `AgentOAuthController` keep container-owned services (`AgentConnections`, and for the filter also `RateLimitProperties` and `RateLimitWindows`) in private final constructor fields. None is returned, serialized or chosen by an HTTP caller, so their six new `EI_EXPOSE_REP2` findings use `managed-dependency`. `AgentConnectionStore` and `AgentAddresses` are `final` and report nothing. `BrowserSessionTransactions`, `PasswordChangeTransactions`, `SessionRevocationTransactions` and `SecurityEventLogger` keep their findings; their source digests were refreshed after reviewing the changes in them that end or record an agent's connection.

## Agent runs source review (ADR-0047 build steps 1 and 2)

`AgentRunController`, `HelperController` and `HelperGateFilter` keep container-owned services (`Helpers`, `HelperTasks`, `AgentConnections`, and for the filter `RateLimitProperties` and `RateLimitWindows`) in private final constructor fields. `PasswordChangeTransactions`, `SessionRevocationTransactions`, `VaultDataKeyReseal` and `VaultSealMigrator` keep `HelperEndings` the same way, so that a password change or a sign-out ends helpers' sessions in its own transaction and a key change moves their rows. None is returned, serialized or chosen by an HTTP caller, so their twelve new `EI_EXPOSE_REP2` findings use `managed-dependency`. `HelperStore`, `HelperSeals` and `AgentRunSwitch` are `final` and report nothing. `BrowserSessionTransactions` and `SecurityEventLogger` keep their findings; their source digests were refreshed after reviewing the changes in them that end or record an agent run and its setup. Step 2 adds no finding: `AgentRuns` and `Runs` return records that copy their collections, and one that carries a plan or a secret hides it in `toString`.
