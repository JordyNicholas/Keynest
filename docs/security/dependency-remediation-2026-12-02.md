# December 2 source dependency findings — partial remediation candidate

> **Update, December 20, 2026 (D31):** resolved by moving Manager Web to Angular 22. Its command-line tool no longer depends on `pacote`, so the lockfile holds no `tar`, and ADR-0005 now sets Node 22.22.3+. The rest of this page is the December 2 record.

## Verified baseline and scope

Approved #379 merged at `7ecb8f645bf2a78ac2301a8302c62374aa72788c`. [Application CI 46842573493](https://github.com/JordyNicholas/Keynest/actions/runs/46842573493) passed, but [dependency matching 46842573507](https://github.com/JordyNicholas/Keynest/actions/runs/46842573507) failed with four affected Web development-package versions. Inventory generation and the unavailable-matcher negative control succeeded; the real OSV scan returned findings (exit 1). Java had no matches in that report. These are confirmed affected-version matches, not proof of an exploited Keynest installation or a complete reachability analysis.

The seven-day artifact `dependency-security-7ecb8f645bf2a78ac2301a8302c62374aa72788c` (ID 15583814589, archive SHA-256 `06bc617298956878e733baa77f8646d662f54ae9830c165476849b31c7cb9f28`) contains source-bound inventories/manifest and the original OSV report. #381 tracks the entire blocking result; #382 scopes the compatible fixes below, including the available tar 7.x point patch. Do not close #381 when this partial candidate lands.

| Package / original version | Original report | Candidate |
| --- | --- | --- |
| http-proxy-middleware 3.0.7 | GHSA-hvp5-3mrg-q5hg; GHSA-vp89-2qrg-8fwc | Pin Angular build consumer to 3.0.11; retain webpack-dev-server's separate patched 2.0.12 API |
| terser 5.46.0 | GHSA-6jpm-p5cq-9q44; patched 5.x begins 5.51.3 | Pin Angular build consumer to 5.51.4 |
| websocket-driver 0.7.5 | GHSA-7487-9gcw-9w8w; GHSA-9g4r-f5gq-qjrr; GHSA-c4gv-fww2-jp3r; GHSA-v36f-rjg3-3v46; GHSA-v674-7268-hvqh | Pin 0.8.3 and exercise actual Faye RFC 6455 transport |
| tar 7.5.23 | 18 advisory records; GHSA-ph3c-p786-j4rp has a 7.5.24 fix, seventeen require 8.x | Pin the compatible 7.5.24 point patch; the 8.x migration remains blocked |

Existing glob/minimatch/uuid/cross-spawn overrides remain. Angular/runtime API versions, application source, Node support policy, session/key/file formats and deployment settings do not change. Development dependencies remain in the scan. Known findings are not waived because application CI passes or a dependency is development-only.

## Consumer checks and compatibility risk

New tests exercise real pacote packing/file extraction and node-gyp-resolved stream extraction/filtering, plus loopback forwarding/filtering/rewriting through proxy v3, the retained two-argument context API through webpack-dev-server's proxy v2, omitted original sources from Terser's input source map, and RFC 6455 text echo/close through Faye's WebSocket driver. The version-range override targets only proxy v3 and preserves the existing patched v2 lock entry. Both tests run against actual consumer resolution, not only installed version numbers. The initial candidate used ancestor/nested overrides: its application install/build passed, but hosted inventory generation rejected shared descendant edges with ESBOMPROBLEMS (run 46848321200). A source correction replaced those with the version-qualified override and a common Terser pin; no gate, graph validator, npm version or scan scope was weakened. Local lockfile-only inventory generation passes after correction; hosted final-source evidence is required.

Driver 0.8.x disables obsolete draft 75/76 protocols by default and hardens parser/buffer limits. The positive test covers the supported modern protocol, not every browser or obsolete protocol. The source-map test verifies omission of a synthetic original-source marker. No account, Vault item, token, key or provider/mailbox is used.

Local `npm ci`, 62 configuration/compatibility tests and the production build pass on Node 24.22.3/npm 11.19.1. The local Chrome build-control launch is unavailable and is not claimed as passed. Exact-source hosted Node 22 Web/browser/build, Java 21/25, consumers, Compose and fresh inventories are required. This partial candidate remains draft while the required dependency gate fails. Fresh candidate scanning must establish which matches remain; a lockfile diff is not scanner evidence.

## Why tar is a separate blocking migration

The original report includes seventeen records requiring tar 8.x (sixteen fixed in 8.0.0 and GHSA-7c32-79xj-j3jp fixed in 8.0.2); GHSA-ph3c-p786-j4rp alone lists a 7.5.24 fix. The candidate takes the compatible 7.5.24 patch for that one record. A 7.x point update cannot establish a clean result; fresh scanning must confirm the remaining seventeen records. Do not describe the point patch as the complete fix.

The locked parents are Angular CLI -> pacote 21.5.1 -> tar ^7.4.3 and its @npmcli/run-script -> node-gyp 12.4.0 -> tar ^7.5.4 path. Upstream manifests inspected December 2 still use tar 7 (pacote 22.0.1 and node-gyp 13.1.0). New parent majors therefore do not by themselves eliminate this dependency. [node-gyp #3395](https://github.com/nodejs/node-gyp/issues/3395) tracks the 8.0.2 upgrade request; migration work also appears in [node-gyp #3353](https://github.com/nodejs/node-gyp/pull/3353) and [pacote #543](https://github.com/npm/pacote/pull/543). Open upstream work is not an adopted, released Keynest dependency.

[tar 8's changelog](https://github.com/isaacs/node-tar/blob/main/CHANGELOG.md) removes Node.js streams/callbacks and the old sync option, changes extraction/creation APIs, and raises the Node floor to 22. The installed pacote fetcher expects `tar.x(...)` to be a Node writable stream; node-gyp has stream/file extraction consumers. A disposable tar 8.0.5 probe confirms the old extraction call returns a Promise without `.on` or `.write`. An application build alone would miss the broken archive-consumer path. Forcing tar 8 into these parents is not a tested remediation.

The accepted [ADR-0005](../architecture/decisions/ADR-0005-java-and-toolchain-policy.md) and coding standards still specify Node 20+. CI/quickstart using Node 22 does not amend that policy. If migration requires raising the supported floor or changing the archive library, propose a separate ADR and verify actual parent APIs, including local-file/stream extraction, failure propagation, cleanup and native-header installation. Prefer compatible maintained releases. Do not add a custom archive parser, unreviewed compatibility shim, vendored fork, postinstall patch or advisory suppression to obtain a green gate.

## Gates, rollout and rollback

Keep #381 open, the dependency job blocking and release/feature merges pending its resolution. No scanner, advisory database, inventory coverage, threshold or exit-code contract changes. No new publication or deployment occurs. This proposal needs exact-source evidence and explicit review of the change before merge; it is not a vulnerability-free or release-ready claim.

Rollback restores only the four package override families/lock resolution and compatibility tests; it reintroduces the original affected versions. No application data migration is needed. Preserve original and fresh reports and track the remaining tar migration separately; neither partial remediation nor rollback resolves the blocker.
