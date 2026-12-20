# Coding standards (lightweight)

Companion to ADRs and [PRODUCT.md](project/product.md). Prefer EditorConfig over ad-hoc formatter debates.

## Indentation

- **2 spaces** everywhere (Java, TypeScript, JSON, YAML, XML, properties, etc.).
- No tabs except `Makefile`.
- Continuation / wrapped lines: also **2** (see root [`.editorconfig`](../../.editorconfig)).
- Do not mass-reformat unrelated files in a feature PR; new and touched code follows this rule.

Root [`.editorconfig`](../../.editorconfig) is authoritative. `apps/manager-web/.editorconfig` only adds TS quote prefs and must **not** set `root = true`.

## Java (Manager API + libs)

- Package layout and thin controllers stay as in PRODUCT / ROADMAP (validate → use case → libs).
- Match neighboring type style in the file you edit; prefer 2-space indent on new files going forward.
- Boolean properties: JavaBean `isX()` / `setX()` (e.g. `isEnabled()`).
- Config types: `@ConfigurationProperties` next to siblings under `dev.keynest.manager.config`.

## TypeScript / Angular

- Single quotes (EditorConfig `quote_type = single`).
- Node 22.22.3+ (or 24.15+, or 26+); Angular major per [ADR-0005](../architecture/decisions/ADR-0005-java-and-toolchain-policy.md).

## Misc

- UTF-8, LF line endings, final newline, trim trailing whitespace (except Markdown trailing breaks).
- Do not commit secrets; keep demo keys out of docker/prod profiles (see Keynest #16).

## Java formatting gate

All configured Java files use the [whole-tree Spotless gate](quality/formatting.md) with the committed two-space Eclipse profile. Run check/apply from the repository root and review the diff. Other languages are not covered by this gate.

## Java static analysis

The [SpotBugs gate](quality/static-analysis.md) checks all production Java modules and requires exact source-reviewed treatment of intentional findings. Run its documented full test/analysis and guard commands; a reporting goal alone is not enforcement. Source edits invalidate associated review digests, so re-review before updating them.
