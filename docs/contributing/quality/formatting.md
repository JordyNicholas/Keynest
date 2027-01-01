# H7 Java formatting

Roadmap M1 H7 / #315, focused slice #319. This gate enforces the existing [two-space coding standard](../coding-standards.md) on every configured Java source. It started as an incremental ratchet; the tree-wide run in #427 formatted all Java source, and the ratchet was then removed (#428). It does not cover Angular or other languages.

## Tools and scope

Spotless Maven **3.12.0** and Eclipse JDT **4.37** are pinned in an explicit, non-inherited root `formatting` profile. The [official Spotless release history](https://github.com/diffplug/spotless/blob/main/plugin-maven/CHANGES.md) records the plugin release; the [Maven guide](https://github.com/diffplug/spotless/tree/main/plugin-maven#eclipse-jdt) documents Eclipse configuration and Git-based incremental enforcement. Eclipse handles this repository's Java 21 source baseline; actual execution on Java 21/25 must be demonstrated by the candidate checks, not inferred from a version setting.

The committed `config/eclipse-java-formatter.xml` sets spaces, two-space indentation and one indentation-level continuation (two spaces), including wrapped parameters/arguments and arrays. The line split is 120. UTF-8, LF, trailing-whitespace removal and final newline are enforced. Comment reflow, import/member rearrangement, cleanup/refactoring steps and formatter-off tags are not enabled. This is source formatting, not static analysis or a security proof. Review future formatting diffs, especially literals/text blocks; do not treat a formatter upgrade as automatically behavior-neutral.

**Whole-tree scope (December 3, 2026).** The original ratchet from adoption commit `c609e9634b731afc0abc4f1b94a09de8f46a1207` checked only Java files changed since that commit. #427 applied the formatter to all 88 remaining files: whitespace only, with identical `javap -c -p -constants` output for every compiled class. Since #428 Spotless checks every configured file on every build, and the wrapper refuses a formatting profile that contains `ratchetFrom` anywhere (plugin level or inside a format). Narrowing the scope again, changing profiles or tools, or adding exclusions requires separate reviewed evidence. The formatting commit is listed in `.git-blame-ignore-revs`; run `git config blame.ignoreRevsFile .git-blame-ignore-revs` to skip it in `git blame`.

Root source patterns cover main and test Java under every `libs/*`, Manager API and the standalone external consumer. The consumer remains standalone: it does not inherit the root POM or gain a formatter/runtime dependency. Generated `target` output and other languages are not Java source targets. New source roots/apps need explicit gate-scope review. CI checks the committed candidate; locally, untracked files under the source patterns are checked too. Out-of-scope files are not a full-repository cleanliness guarantee.

Formatting changes are whitespace only. No business code, policy/crypto behavior, API, key/session/schema contract or saved data is rewritten.

## Local commands and checkout requirements

From the repository root, with the supported JDK and Maven:

```bash
python3 scripts/java_formatting.py check
python3 scripts/java_formatting.py apply
python3 scripts/java_formatting.py check
```

The wrapper first refuses a formatting profile that contains `ratchetFrom`, then runs `mvn -B -N -Pformatting com.diffplug.spotless:spotless-maven-plugin:check` or `:apply` (the full name, because Maven looks a `spotless:` prefix up on Maven Central). `check` is read-only. `apply` changes working-tree Java files; inspect that diff before committing. No hook, automatic commit, member/import rewrite or application refactor is installed. The `-N` root command intentionally formats all configured source patterns without changing the consumer/child build graphs.

Git history is no longer needed for formatting. Normal builds, Docker build contexts and published library POM consumers do not activate the profile. No formatter dependency or JVM agent is added to application runtime.

## Real rejection and repair probes

`python3 scripts/verify_java_formatting.py` exercises **committed HEAD** in a uniquely allocated, detached temporary worktree. It never applies formatting to the caller's checkout. Commit formatter configuration changes before using this harness; use the commands above for uncommitted working-tree edits.

On each JDK, the harness first checks the actual candidate, then stages payload-free malformed Java probes for a new library main class, Manager test class, both consumer main/test classes and an edited legacy policy enum. Each must fail specifically for formatting, change under `apply`, then pass `check`; new-class probes also check two-space method and parameter-continuation indentation. It temporarily adds a `ratchetFrom` to the private copy's profile, requires the wrapper to refuse it before Maven, and verifies recovery after removing it. Maven source-diff output is captured, not printed/uploaded; only fixed categories and synthetic source-path outcomes are reported. The private index/files and worktree are cleaned up on success/failure, without force-updating any branch or other worktree.

These probes verify gate behavior, not application tests. CI runs them before existing coverage rejection cases and the full Java test suite, then enforces measured coverage floors. Both Java job names remain unchanged; the job has a 40-minute bound and each probe subprocess has a 15-minute bound. The wrapper resolves Maven from PATH (including its Windows launcher), bounds Git lookup to 30 seconds and the Maven process to 14 minutes, leaving time for child exit before private-worktree cleanup. The Maven limits leave room for Maven Central rate-limit retries (`.mvn/maven.config`), which can add about nine minutes for one artifact. OS-specific execution beyond the actual CI environment is not claimed. Angular, both independent consumers and packaged/hosted Compose/browser checks stay required. No source-bearing formatter artifact is uploaded, and no CI permission, action SHA, external reporting service or opt-in publication behavior is changed.

## Evidence, limits and rollback

Record exact final-source seven-check/scanner results and both-JDK formatter probe outcomes on #319/the PR. Local XML/Python syntax, actionlint, whitespace/token-diff checks do not substitute for executing the formatter. Build-plugin/formatter transitive supply-chain coverage is not established by the existing runtime/test dependency SBOM; pins and upstream documentation were reviewed separately. No independent audit, production performance, deployment or release is claimed. Coverage and architecture are already separate H7 controls; static analysis remains outstanding.

Rollback removes the formatting profile, formatter configuration, wrapper, Java-only CI/history/probe steps and this guide/standards link, optionally reverting the entrypoint whitespace change. Restore the prior Java-job timeout/checkout settings if reverting that slice. Preserve all seven checks, coverage/architecture tests, dependency scanning and explicit publication. This reopens incremental-formatting detection without a runtime/data migration and does not accept any threat-model residual risk.
