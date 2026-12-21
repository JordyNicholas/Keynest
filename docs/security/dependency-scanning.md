# Source dependency inventories and vulnerability checks

This Phase 7 follow-up is separate from the immutable `v0.1.0` source release, which did not include an SBOM. A passing inventory-generation step does not establish that dependencies are vulnerability-free, or constitute an independent security audit.

## Workflow and scope

`Dependency inventories and vulnerability check` runs on pull requests, main pushes and manual invocation. It has only `contents: read`, no stored checkout credential, no secrets or publication permission, and a 20-minute job limit. Existing application verification remains in the separate CI workflow.

The Java inventory uses pinned `org.cyclonedx:cyclonedx-maven-plugin:2.9.3:makeAggregateBom`, CycloneDX 1.6, and all reactor compile/provided/runtime/system/test scopes. Maven builds/installs the reactor into the disposable runner before generation; normal tests still execute in CI. The Web inventory uses pinned npm 11.19.1 on Node 22, with `sbom --package-lock-only --sbom-format=cyclonedx` and dev/optional/peer inclusion. CI installs only this inventory tool globally with lifecycle scripts disabled; it does not install or change application dependencies. npm 10.9.9 emitted duplicate component identities in the initial rehearsal and was rejected. The validator requires the pinned generator version rather than relaxing coverage/graph checks.

Validation requires the expected source root versions, all four Java modules, all npm lockfile coordinates, package URLs, and a dependency graph without missing/duplicate references. A manifest records the actual checkout commit, input/output SHA-256 hashes, counts, tool versions and scope. PR runs normally inventory GitHub's synthetic merge checkout; use the manifest's commit rather than attributing it to an untested branch head. BOM timestamps/serial identifiers may vary; reproducibility here means a repeatable resolved inventory and explicit provenance, not byte-identical output across tool/runtime versions.

These inventories exclude OS/container base packages (the [container image scan](#container-image-scan) covers those), generator/scanner toolchain dependencies and the standalone consumer example. They are source dependency metadata, not proof of deployed or reachable code, complete license compliance, signed provenance, or an image scan. Maven dependency resolution and the committed npm lockfile determine the package graph; registry/database coverage and changes remain relevant limits.

## Scan behavior and artifacts

OSV-Scanner 2.7.1 is downloaded from Google's official GitHub release and checked against the pinned Linux amd64 asset SHA-256 `fb7dab19a8bd9bbe5c3189f09d4b7ee1820c9553a23bac202648a56efd2f6ee8`. Only the two validated SBOM files are passed as scan inputs, with transitive re-resolution disabled. The scanner does not run its remediation commands or modify dependencies.

OSV's documented exit 0 means packages were scanned without matching known findings; 1 means findings; 127 is a general error and 128 means no packages found. Other error codes also fail the step. Before the real scan, a bounded rehearsal uses the validated Web inventory with a process-local unreachable proxy; it must return a scanner-error code rather than 0 or a findings code. Its temporary output and diagnostics are not uploaded. This verifies the selected tool's actual failure behavior without changing the real scan's environment. No `continue-on-error`, scanner-side suppression or automatic fix is configured. The scan step treats exit 1 as "findings to judge" and fails on every other non-zero code; the next step judges the findings (see [Accepted findings](#accepted-findings)). An API outage, parsing failure, absent report or empty scan must be investigated as incomplete verification, not converted to a clean bill of health. Inspect the workflow step outcome as well as the JSON report: an uploaded artifact alone does not prove a completed scan.

The scanner sends public package names/versions/ecosystems (and supported file hashes) to OSV's advisory service; its documented supplementary sources include deps.dev and package registries. No Vault, account, backup, key, token or runtime database is an input. Run this workflow on the public source checkout; future private dependencies require reviewing metadata egress first.

The seven-day artifact includes only `java.cdx.json`, `web.cdx.json`, `manifest.json` and `osv.json` when produced. Missing files and earlier failures remain visible in the run; do not interpret partially uploaded outputs as success. The executable, logs, environment, caches, database and build archives are not uploaded.

## Review and triage

Record the source SHA, workflow URL, successful inventory/scan steps, package/advisory identities and any matching-service failure. A finding is a triage input: confirm affected version/range, dependency path, build/runtime scope and applicability before choosing a patch. Keep development/test dependencies visible. An acceptance needs a reviewed reason and an expiry, recorded as described below. Fixes use focused PRs and relevant regression/build checks, not unreviewed mass upgrades. A future release must generate inventories on its own exact revision; these artifacts are not retroactively attached to `v0.1.0`.

Local generation requires Java 21+/Maven 3.9+, Node 22/npm, and the same commands shown in `.github/workflows/dependency-security.yml`. From a clean committed checkout, run the Maven goal, create the output directory, generate/copy both inventories and run `python3 scripts/dependency_inventory.py`. The validator refuses tracked source changes to keep its commit attribution honest. Temporary untracked files are not scan inputs; only the explicit SBOMs are scanned. Use the pinned scanner on Linux amd64 or obtain and independently verify the official asset for your own platform.

Rollback removes this workflow, validator/tests and guide. It changes no application data, runtime dependencies or published tag.

## Accepted findings

`scripts/check_osv_findings.py` reads the complete `osv.json`, [`config/osv-accepted.json`](../../config/osv-accepted.json) and the Web lockfile. The step fails when:

- a reported finding is not listed by exact advisory ID, ecosystem and package;
- a listed finding is reported for a version outside its accepted major version;
- a listed entry has expired (it stays valid through its `expires` date, UTC), is incomplete or duplicated, or is no longer reported (stale entries must be removed);
- a listed npm package has any lockfile instance that is not development-only. Only `lockfileScope: dev` is supported; a runtime dependency cannot be accepted this way.

The scanner report is never filtered, so accepted findings stay visible in the uploaded artifact. The evaluator's rejection cases run as unit tests in the same workflow.

**Current acceptance:** none. The 22 advisories in `tar` 7.5.24 accepted under #381 (December 2, 2026, #397 and #404; extended December 11, #439) were removed on December 20, 2026 (D31): Manager Web moved to Angular 22, whose command-line tool no longer depends on `pacote`, so the Web lockfile holds no `tar`. `scripts/source_release.py` still refuses any scan report that contains vulnerabilities, and a new acceptance needs a new decision recorded here.

**Karma's glob 7 (December 11, 2026, #439; removed December 14, 2026, #478):** GHSA-c6wh-w8c3-cv3g in `glob` 7.2.3 was accepted until January 15, 2027, because Karma required glob 7 and no patched 7.x release exists. The Web unit tests now run on Vitest (#478), Karma and `rimraf` 3 are gone, and the lockfile holds no `glob` 7, so the acceptance has been removed.

**semver 7 ReDoS (December 15, 2026):** GHSA-rfgr-cjwv-66j6 (CVE-2026-137201, medium) was published on December 15 for `semver` before 7.8.6: very long crafted range strings make range parsing slow. Every lockfile instance of `semver` 7 is development-only (the Angular CLI and build tools, which parse ranges from package manifests). A `semver@^7.0.0` override now moves it to the fixed 7.8.6, so no acceptance is needed. `semver` 6.3.2 under Babel is already the fixed 6.x release.

## Container image scan

The source inventories above leave out the operating-system packages of the Manager API image. Since ADR-0033 build step 6 (T15), the CI workflow's **Hosted Compose smoke** job scans the image it builds, on every pull request and main push, before the smoke test runs against it.

- **Scanner:** Trivy 0.77.0, downloaded from Aqua Security's GitHub release and checked against the SHA-256 of `trivy_0.77.0_Linux-64bit.tar.gz` pinned in `.github/workflows/ci.yml`. The workflow never uses `aquasecurity/trivy-action` or `setup-trivy`, whose tags were rewritten in the March 2026 compromise ([GHSA-69fq-xp46-6x23](https://github.com/aquasecurity/trivy/security/advisories/GHSA-69fq-xp46-6x23)). A new version needs a reviewed change of both the version and the checksum.
- **What it covers:** the base image's operating-system packages and the Java libraries inside the application JAR. Trivy downloads its vulnerability databases from a container registry; it sends no image content, and runs with its version check and telemetry off. A failed scan is retried twice, and then the step fails. A scanner that could not run is never treated as a clean result.
- **What fails the build:** `scripts/check_image_findings.py` reads the whole report and fails on any **high or critical** finding that has a fixed version, unless [`config/image-accepted.json`](../../config/image-accepted.json) lists it. Trivy's own configuration and ignore files are switched off, so nothing else can hide a finding. Findings with no fixed version yet are printed but do not fail, because no rebuild could remove them. Medium and low findings are in the report and do not fail.
- **Accepting a finding:** an entry names the advisory ID and the package, the issue that tracks it, a reason and an expiry. An acceptance may run at most 45 days. It fails once it has expired, and it fails when the finding is no longer reported. The usual way out is a rebuild on a patched base image, which is what the expiry pushes toward. Current acceptance: none.
- **First run (December 21, 2026):** the scan found fixable high findings in the base image's C library and `passwd` packages, and in Pebble, Canonical's service manager, which ships in the base image. The API image now installs the distribution's pending security updates when it is built and removes Pebble, which it never runs.
- **Output:** the full Trivy report and a CycloneDX SBOM of the image, kept as the `manager-api-image-scan` artifact for seven days. When the image is published, that SBOM is attested to the image's digest (see [checking a release](release-verification.md)).

## Primary references

**Resolved December 20, 2026 (D31):** the Angular 22 upgrade removes `tar` from the Web lockfile; the record below is kept as history. Main `7ecb8f645bf2a78ac2301a8302c62374aa72788c` passes application CI but has a real affected-version scan failure under #381. The [December 2 remediation record](dependency-remediation-2026-12-02.md) separates #382's compatible proxy/minifier/WebSocket fixes and tar 7.x point patch from the incompatible tar major migration. Keep the full development graph in every scan. The remaining tar 7.x findings are accepted with an expiry under [Accepted findings](#accepted-findings) (#397); that acceptance and a partial patch are neither a fix nor a release approval.

- [CycloneDX Maven plugin and aggregate goal](https://cyclonedx.github.io/cyclonedx-maven-plugin/)
- [npm 10 SBOM command](https://docs.npmjs.com/cli/v10/commands/npm-sbom/)
- [OSV 2.7.1 release](https://github.com/google/osv-scanner/releases/tag/v2.7.1)
- [Pinned source-scan contract](https://github.com/google/osv-scanner/blob/v2.7.1/docs/scan-source.md)
- [Pinned output/exit-code contract](https://github.com/google/osv-scanner/blob/v2.7.1/docs/output.md)

## Ongoing checks

In addition to PR, main-push and manual runs, the workflow checks the default branch every Monday at 12:17 UTC (09:17 America/Sao_Paulo). GitHub scheduled execution may be delayed; inspect the actual run date/source manifest rather than treating the schedule as a monitoring SLA. Findings without an exact, unexpired [acceptance](#accepted-findings), and scanner/service errors, fail the run and use ordinary repository Actions notifications; no external messaging, issue creation, scanner-side suppression, automatic dependency update or publication is configured; accepted findings are judged after the scan as described above. Workflow artifact retention remains seven days.

Application and interoperability action references are pinned to verified official v4 commits, and checkouts do not persist repository credentials. Pinning limits mutable-ref exposure; it does not audit upstream action code. Release signing and the image scan are described in [checking a release](release-verification.md) and [container image scan](#container-image-scan). Future action updates require reviewed SHA changes and the affected gates. Existing explicitly invoked GHCR publication permissions and behavior remain unchanged.
