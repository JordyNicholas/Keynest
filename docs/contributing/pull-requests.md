# Project ↔ PR operating model

Keynest uses **GitHub Issues + Projects** as the source of truth for delivery
(same board model as **TokenForge** and **Flux**). Issue bodies follow the
**Lume** pattern (Description / Approach / Definition of done) — see
[reference/board.md](project/board.md).

Branch names help humans and automation, but the **real link** is always an
issue reference on the pull request.

## Branch naming

```text
KN#<issue-number>
KN#<issue-number>-short-slug
```

Examples: `KN#12`, `KN#18-seal-rewrap`.

`KEYNEST#<n>` is also accepted by automation (case-insensitive).

The workflow `.github/workflows/project-pr-lifecycle.yml` parses this pattern and
appends `Closes #<n>` to the PR body when it is missing. A PR that delivers only part
of a multi-PR issue opts out by writing `Refs #<n>` (or `Ref`, `Part of`, `Relates to`)
in its title or body. The workflow then leaves the issue open on merge, and board sync
leaves its Project status unchanged (#418, #420).

## Pull requests

Every task PR should:

1. Use a `KN#<n>` branch name when possible.
2. Include `Closes #<n>` (or `Fixes` / `Resolves`) in the PR body — this
   **auto-closes the issue when the PR merges**.
3. Prefer opening as **Ready for review** when you want peer review; use
   **Draft** while still implementing.
4. Map to **one existing Issue** (do not open orphan PRs).
5. Be **green on CI** before merge.

### Merge approvals

Get the maintainer's explicit approval for **major** changes, which include every feature change and every security-sensitive change. **Non-major** changes, as defined in [merge classes](#merge-classes), can merge after a passing review by the dedicated review agent and all required CI checks on the final head commit; documentation-only PRs are one kind of non-major change. Since December 2, 2026 the maintainer is the implementation agent; see the [maintainer handover](../../AGENTS.md#maintainer-handover--december-2-2026) for how it approves its own major changes.

Security-sensitive changes require **the maintainer's explicit approval of the reviewed change before merge**, recorded as a decision comment on the PR (see the [maintainer handover](../../AGENTS.md#maintainer-handover--december-2-2026)). This covers crypto/envelopes, key custody, auth/sessions, authorization, reveal/export, AI credential handling/egress, agent permissions/approvals, and infrastructure changes that alter trust boundaries. A green build alone does not replace this decision. Do not enable auto-merge or bypass review rules for these changes.

The PR must explain behavior, validation, data/config/API compatibility, and migration or rollback requirements. See the [canonical roadmap](project/roadmap.md) for release gates and the [verified baseline](../archive/engineering-baseline.md) for the starting state.

### Merge classes

Recorded December 2, 2026 (#387). Classify every PR before opening it, write `Merge class: major (M-x[, M-y])` or `Merge class: non-major (N-x)` in the PR body with a one-line reason, and re-check the class before merging.

**Major — needs the maintainer's explicit approval of the reviewed change.** A PR is major if any of these is true:

| # | Trigger | Examples |
| --- | --- | --- |
| M-a | New feature or new user-visible behavior | New UI screen, new endpoint, new policy capability, changed default behavior |
| M-b | Security-sensitive area | Cryptography/envelopes, key custody, authentication, sessions, cookies/CSRF, authorization, reveal/export/restore, login throttling, rate limiting, AI credential handling or egress, agent permissions/approvals, CSP/headers, trust-boundary infrastructure |
| M-c | Database migration or change to stored data | Any new `V*__*.sql`, data backfill, retention change |
| M-d | Public contract change | HTTP API shape or status codes, library public API, Seal format, policy schema, `.keynest` backup format, configuration property names or defaults, environment variables |
| M-e | Runtime dependency change | Adding a runtime dependency, any minor or major upgrade of one, any security advisory remediation |
| M-f | CI or release change that alters trust or publication | Workflow permissions, secrets, action pins, publication, tags, releases, Maven Central |
| M-g | Relaxing or removing a quality or security gate | Lower coverage floor, new suppression, disabled test, removed ArchUnit rule |
| M-h | Governance and direction | Accepting an ADR, changing roadmap scope, sequence or priorities, changing `AGENTS.md` rules beyond recording a maintainer instruction, deleting user-facing documentation |

**Non-major — may merge after a passing review-agent review and all required CI checks.** A PR is non-major only if no major trigger applies **and** it is one of these:

| # | Type | Conditions |
| --- | --- | --- |
| N-1 | Documentation-only | Corrections, sync with merged code, link fixes, new *proposed* design notes or ADR drafts (status `Proposed`, never `Accepted`) |
| N-2 | Tests-only | New or stronger tests, fixtures, test utilities; no production code change |
| N-3 | Behavior-preserving refactor | Outside M-b areas; existing tests pass unchanged; no public contract change |
| N-4 | Quality-gate tightening | New ArchUnit rules, a higher coverage floor, extra lint or documentation checks that need no new CI permissions |
| N-5 | Bug fix outside M-b areas | Includes a regression test that fails before and passes after; no contract change |
| N-6 | Development-only dependency patch bump | Test or build scope only, patch version, no advisory involved |
| N-7 | Roadmap status reconciliation | Status, PR links or evidence for delivered items; no change to scope, sequence or priority |
| N-8 | The sanctioned tree-wide formatting PR | Formatter output only, verified by a clean build and full test run |

**Tie-breaker.** If the class is unclear, or a PR mixes major and non-major parts, treat it as major or split it so the non-major part can merge alone.

**ADRs.** An ADR becomes `Accepted` only with explicit maintainer approval. A draft ADR can merge as a non-major documentation PR only if its status is `Proposed` and its text states that it authorizes no implementation.

**Required checks.** The `main` ruleset requires a pull request but no specific status checks. Until the owner adds required checks to the ruleset, "required CI checks" means every check that runs on the PR's final head commit, except the dependency gate when the rule below applies. A check that fails for a recorded flaky cause (#328) may be re-run once, with the run link recorded on #328.

**Maven Central rate limits.** Every Maven build in the repository, on CI runners and inside the API image build, reads `.mvn/maven.config`, which has Maven retry a download that Maven Central answers with HTTP 429 or 503 up to eight times, waiting 15 seconds and then longer on each try, or as long as the server asks. Failed connections are also retried up to eight times. Those waits can add about nine minutes for one artifact, so the Maven (Java 21 and 25) jobs allow 25 minutes, the Hosted Compose smoke 30, and the formatter check gives Maven 14 minutes. Other Maven jobs run with a warm cache and keep their limits. A check that still fails on a 429 after those tries is an outside-service failure as below.

**Outside-service failures.** A required check that fails only because an outside service refused or dropped a request may be re-run once on the same head commit. Examples are Maven Central or another package registry answering HTTP 429 or 5xx, and a connection reset during a download. All of these must hold:
- **The outside service is the cause.** The log shows the step stopped while resolving or downloading what it needed, before its test or gate produced a verdict. It names the outside service, the refused artifact or plugin, and the status code or connection error. No other error appears.
  - A generic closing line, such as a script's "unavailable" message, does not count as evidence on its own. The refusal of an artifact that step needed must appear above it.
  - Later steps that failed only because of the first failure do not disqualify the re-run.
- **No test or gate assertion failed** in any job of the run.
- **The re-run is recorded on #458 before merging.** The record names the PR, the head commit, the failed job, the log line, and the re-run link and its result. Once #458 closes, records go to the issue its closing comment names.

"Once" means at most one re-run per check per head commit, under this rule and the #328 rule together. A "Re-run failed jobs" that also re-runs dependent jobs skipped because of the failure counts as that check's single re-run. "Re-run all jobs" is not used for this. If two checks on the same head fail this way, each may be re-run once, and both are recorded.

If a re-run fails for any reason, the check counts as failed: the maintainer fixes the cause or pushes a real change. A dependency-check failure qualifies for the known-failing exception below only when its log shows exactly the recorded findings. An outage in that check is handled by this rule instead.

The owner decided this rule on December 8, 2026 (major class M-g, D15). #458 also tracks caching to reduce these failures.

**Known failing dependency gate.** While the dependency check fails on `main` for a recorded open issue (none at present; the tar 7.x advisories in #381 ended with the Angular 22 move, D31), a PR may merge with that one check failing only if it changes no dependency manifest, lockfile or override (`pom.xml` files, `package.json`, `package-lock.json`) and none of the scanner's own workflow, scripts or acceptance list (`.github/workflows/dependency-security.yml`, `scripts/dependency_inventory.py`, `scripts/check_osv*.py`, `scripts/tests/test_dependency_inventory.py`, `scripts/tests/test_check_osv_findings.py`, `config/osv-accepted.json`) and every other check passes. The PR body names the issue and states that the scanner input is unchanged. A PR that touches any of those files must pass the dependency check. This is a recorded maintainer decision (M-g), and it ends when #381 closes.

**Non-major procedure.** Open ready for review with the class line; get a passing review from the dedicated review agent (it tests and validates the final head); wait for all required checks on the final head commit; re-read the diff and confirm no major trigger applies; merge with the repository's existing merge style; confirm the linked issue closed and delete the head branch.

**Major procedure.** Open ready for review with the class and reasons; get a passing review from the dedicated review agent and green CI; for M-b changes, also record the affected threat-model entries and the negative and failure-path tests; record the maintainer decision as a PR comment (what was reviewed, why it is acceptable, residual risk, rollback); then merge. If later commits change behavior, record a new decision. A green build alone is not approval.

## Board Status automation

Columns: **Todo → In Progress → Ready for Review → Done** (+ **Epics Finished** for epics).

| Event | Board Status |
| --- | --- |
| Draft PR opened / converted to draft | In Progress |
| PR opened ready for review / marked ready | Ready for Review |
| Commits pushed to a non-draft PR | Ready for Review |
| PR merged / linked **story** issue closed | Done |
| Last child story of an **`[Epic]`** closed | Epic auto-closes → **Epics Finished** |
| **`[Epic]` issue closed** | **Epics Finished** |
| Child story of a closed **`[Epic]`** reopened | Epic reopens → Todo |
| **`[Epic]` issue reopened** | Todo |
| PR closed without merge | Todo |

Epics are detected by title prefix `[Epic]`. Story/task issues use **Done**.
The epic Action re-asserts **Epics Finished** after a short delay so the
built-in “closed → Done” project workflow does not win the race.

Also enable at the repository/project level:

- **Automatically delete head branches** after merge
- Built-in Project workflows: item closed → Done, PR merged → Done,
  PR linked to issue, item added → Todo
  (epics are corrected to **Epics Finished** by the Action above)

## Secret required

Repository secret `PROJECT_TOKEN` must be a PAT (or GitHub App token) that can
update the user Project board. Recommended fine-grained scopes:
**Contents: read**, **Issues: write**, **Pull requests: write**, **Projects: write**.

Without it, issue linking still works with `GITHUB_TOKEN`; board Status sync is
skipped (workflows emit a warning).

Create / refresh project IDs with:

```bash
PROJECT_TOKEN=… ./scripts/setup-github-project.sh --link-issues
```

Then paste the printed `PROJECT_*` / `STATUS_*` values into
`.github/workflows/project-pr-lifecycle.yml` and
`project-epic-lifecycle.yml`.

Workflow files: `.github/workflows/project-pr-lifecycle.yml`,
`project-epic-lifecycle.yml`.
