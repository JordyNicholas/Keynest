# Library compatibility policy

This page says what each Keynest library keeps stable from one release to the next, and how a change that breaks something is announced. It covers the three Java libraries, the Seal envelope they write, and the password policy documents they read. Owner decision D6 ([roadmap §7](../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions)) asked for this policy before the libraries are published to Maven Central; it is roadmap item C6, first part.

The Manager API and the `.keynest` backup format are not covered here. They have their own contracts: the [API reference](../api/README.md) and the [backup format reference](../api/vault-portability.md).

## What is covered

| Part | Covered |
| --- | --- |
| Java API | Every `public` type and member in `dev.keynest.seal`, `dev.keynest.policy` and its subpackages, and `dev.keynest.generate`, in the artifacts `dev.keynest:keynest-seal`, `dev.keynest:keynest-policy` and `dev.keynest:keynest-generate` |
| Seal envelope | The bytes that `KeynestSeal` writes and reads: format v1 ([ADR-0003](../architecture/decisions/ADR-0003-keynest-seal.md)) and format v2, suite `0x0001` ([ADR-0024](../architecture/decisions/ADR-0024-seal-v2-envelope.md)) |
| Password hashes | The Argon2id strings that `PasswordHasher` writes and verifies |
| Policy documents | The [policy schema](../schemas/password-policy.schema.json) (document versions 1 and 2), the built-in documents in `keynest-policy` (`keynest.default.v1`, `keynest.length-blocklist.v1` and the four `keynest.kind.*.v1` documents), and the Password Rules language reader and writer |
| Answers | Violation codes (`password.*` and `secret.*`) and the answers pinned by the shared test vectors in `libs/keynest-policy/src/test/resources/vectors/` |

Not covered: anything that is not `public`, test code, the Manager's own classes, the exact text of exception messages, and the passwords that `PasswordGenerator` makes (they are random; only their fit to the policy is promised).

## Versions

Releases use [Semantic Versioning](https://semver.org/). All three libraries share one version number and are released together.

- **Before 1.0 (now, 0.x):** a minor release (0.1 to 0.2) may change the Java API in a way that breaks callers. When it does, the [changelog](../../CHANGELOG.md) says so under the release with the steps to move. A patch release (0.1.1 to 0.1.2) never breaks the Java API.
- **From 1.0:** only a major release breaks the Java API. A minor release adds; a patch release fixes.
- **Stored data is stricter than the Java API, from today.** The promises for envelopes, hashes and policy documents below hold in every release, 0.x included, because callers keep that data for years.

## Java API

- **Deprecation before removal.** A public type or member is marked `@Deprecated` with its replacement in at least one release before it is removed, and the removal waits for a minor release (0.x) or a major release (1.0 and later).
- **Provisional parts.** The Seal v2 methods (`sealV2`, `openV2`, `rewrapToV2`, `rewrapV2`, `open(byte[], byte[], byte[], Set<SealFormat>)`, `fingerprint(SealV2Envelope)` and `SealV2Envelope`) are provisional until the libraries are first published (D6). They may change in a minor release without a deprecation period; the envelope bytes they write may not (see below). The [library guide](README.md#contracts) marks a part provisional wherever it is.
- **Exceptions.** The exception types each method documents stay the same. Messages may change and never contain the input.
- **Java version.** The libraries are compiled for Java 21 (`maven.compiler.release=21`) and tested on Java 21 and 25 ([ADR-0005](../architecture/decisions/ADR-0005-java-and-toolchain-policy.md)). Raising the minimum Java version is a breaking change: it waits for a minor release (0.x) or a major release (1.0 and later) and is announced one release ahead.
- **Dependencies.** A change of a runtime dependency that callers can see (such as Jackson for policy documents or the Argon2 binding for hashes) is listed in the changelog. Dependency updates for security fixes can come in a patch release.

## Seal envelope

Envelopes are stored data. Every release keeps these promises, 0.x included.

- **Every format a release ever wrote stays readable.** Today that is v1 and v2 (suite `0x0001`). Reading a format is never dropped without a major release, a deprecation period of at least one release, and a documented way to rewrap old envelopes (`rewrapToV2` today).
- **The bytes don't change.** For a given key, nonce, key ID, caller AAD and plaintext, a format writes the same bytes in every release. The known-answer vectors, made by independent scripts (`scripts/generate-seal-v1-vectors.py` and `scripts/generate-seal-v2-vectors.py`) and pinned in `SealV1KnownAnswerTest` and `SealV2Test`, must stay byte-identical. Changing one is a breaking change and needs an ADR.
- **What a release writes by default changes only in a minor or major release.** `seal` writes v1 today. A release that changes the default says so in the changelog, and the reader in that release and the one before it opens both.
- **New formats and suites come only through an ADR** with known-answer vectors, cross-version negative tests and a rollout plan, as ADR-0024 sets out. A new suite gets a new suite number; an existing suite's meaning never changes.
- **Callers choose what they accept.** `open(bytes, key, aad, allowedFormats)` opens only the formats the caller lists, so a caller can refuse an older format once its data is moved.
- **Reserved AAD prefix.** Seal v2 reserves caller AAD that starts with the bytes `keynest-seal/`. Don't start your own Seal v1 AAD with it ([library guide](README.md#contracts)).

## Password hashes

- Every release verifies every hash string an earlier release wrote, whatever Argon2id parameters it was written with. The parameters are part of the string.
- Changing the default parameters of `PasswordHasher()` is allowed in a minor release and is listed in the changelog. Older hashes keep verifying; callers that want the new parameters rehash after the next successful verification.

## Policy documents

Policy documents are stored data too, and these promises hold in every release.

- **Every document version a release could read stays readable with the same meaning.** A release that reads version 2 reads version 1 documents exactly as before ([ADR-0030](../architecture/decisions/ADR-0030-policy-interoperability.md) §1).
- **New rules come with a new document version.** A rule that changes what passes or fails needs a new `version` number in the schema; existing versions never gain a field or a meaning.
- **Older releases refuse newer documents.** The schema refuses unknown fields and versions, so a release that only knows version 1 refuses a version 2 document instead of reading it wrongly. This is deliberate: refusing is safer than checking passwords against half the rules.
- **Writers write the lowest version that holds the rules.** `PolicyDocumentWriter` writes version 1 unless the rules need character sets or a run limit, so documents stay readable by older releases where they can be.
- **Built-in documents never change once released.** A document's ID carries its version (`keynest.default.v1`). If its rules must change, the new rules ship under a new ID (`.v2`) and the old document stays loadable, so a password checked under an ID keeps the same answer.
- **Reserved IDs.** IDs that start with `keynest.` are for Keynest's own documents. `keynest.kind.` is reserved for the credential kinds ([ADR-0031](../architecture/decisions/ADR-0031-credential-kinds.md) §2), and the Manager uses `keynest.account.` and `keynest.site.` for its own rules. Give your own documents IDs outside `keynest.`.
- **Password Rules language.** The reader stays strict: input it refuses today stays refused unless an ADR widens the grammar. A widened grammar is a minor-release change.

## Violation codes and shared answers

- **Codes are stable.** A `password.*` or `secret.*` code keeps its meaning and its spelling. A code is never reused for another meaning.
- **New codes can appear in a minor release.** Treat a code you don't know as a refusal, and show a general message for it.
- **The shared vectors are part of the contract.** The answers in `password-policy-checks.json` and `credential-kind-checks.json` are what the Java library and Keynest's browser checks must both give. Adding cases is normal; changing the expected answer of an existing case is a breaking change, listed in the changelog with the reason.

## How a change is announced

- Every release's changelog entry says, for each library, whether anything covered here changed, and gives the steps to move when it did.
- A deprecation names the release it started in and the earliest release that may remove it.
- A change to the envelope, hash or document promises on this page needs an ADR and the owner's yes, like any other security change (D17).

## Publishing

The libraries are distributed as source today ([v0.1.1](../releases/0.1.1.md)); the [standalone example](../../examples/external-consumer/README.md) shows how to build and use them. Publishing to Maven Central waits for the Seal v2 container evidence (#449) and for signing credentials the owner holds (D6). The artifact coordinates and this policy stay the same when publishing starts.
