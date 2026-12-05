# ADR 0024 — Seal v2 envelope: authenticated header and algorithm agility

## Status

**Accepted** — December 5, 2026 (America/Sao_Paulo), by recorded maintainer decision on the PR that changed this status (#432, refs #415), under the owner's delegation D12(b) ([roadmap §7](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions)). Proposed December 3, 2026 (#415, #430). Roadmap M2 Track A "Seal v2 header decision" and maintainer decision D11.

Acceptance fixes the format and migration design below. It does **not** switch anything on:
- Seal v1, its API, its tests and every stored envelope stay as they are until implementation PRs land.
- Implementation goes through focused major PRs (M-b, M-d; M-c where stored data is rewrapped), each with the evidence listed under "Required evidence". The first is the fixed-nonce Seal v1 known-answer vectors.
- The Manager writes v2 only behind a switch that defaults to v1 until the rollout evidence exists. The format floor is raised only by an operator.
- The reserved suites `0x0101` and `0x0102` remain unusable until their own D11-compliant ADRs are accepted.

## Context

[ADR-0003](ADR-0003-keynest-seal.md) defines Seal v1. In the v1 layout, the header is not authenticated:

```
version (1) = 0x01 | algorithmId (1) = 0x01 | keyIdLen (2, big-endian) | keyId | nonce (12) | ciphertext | tag (16)
```

- **Authentication covers too little.** AES-256-GCM authenticates the ciphertext and the caller-supplied AAD only. The [November 24 clarification](ADR-0003-keynest-seal.md#clarification--seal-v1-header-key-id-november-24-2026) records that `keyId` is untrusted routing metadata. Changing it can leave `open` successful. `version` and `algorithmId` are checked against expected constants, so changing them makes `open` fail. But they are not bound to the ciphertext; an allowed value is never authenticated.
- **Keyring lookup will need a trustworthy ID.** The M2 keyring work (resolve a key by ID, rotate, rehearse a rotation) will select keys from that ID. An unauthenticated ID is acceptable only while there is a single key. Once a keyring chooses the key, a header that a database writer can swap invites confusion and downgrade attempts.
- **There is no room for new algorithms.** `algorithmId` is one byte with one value, and there is no space for algorithm parameters. D11 requires that new public-key use (per-user key custody, team sharing, wrapped DEKs) can be post-quantum or hybrid. A wrapped-key mode needs somewhere to put a KEM ciphertext: 1,088 bytes for ML-KEM-768, plus 32 bytes for X25519. In v1 that would mean another format break.
- **Publication waits on this.** D6 delays Maven Central publication until this header decision is made, so the published library does not freeze the v1 shape.

The symmetric primitives are not the problem. #415 records that AES-256-GCM, Argon2id and SHA-256 keep adequate strength against known quantum attacks. This ADR changes the packaging, not the cipher.

## Decision

### 1. Layout

Seal v2 uses a new version byte and a header that is fully authenticated:

```
version   (1)  = 0x02
suite     (2)  big-endian; registry below
flags     (1)  = 0x00 in v2.0; any other value is refused
keyIdLen  (1)  1..255
keyId     (keyIdLen)  strict UTF-8, no NUL, as supplied by the caller
extLen    (2)  big-endian, 0..65535
ext       (extLen)    TLV list, see §3; empty for suite 0x0001
nonce     (12) random
ciphertext
tag       (16)
```

- The header is everything from `version` through `ext`.
- A parser reads exactly the declared lengths. It refuses:
  - trailing or missing bytes;
  - an unknown `version`, `suite` or `flags` value, and suite `0x0000`, which is never valid;
  - a `keyIdLen` of 0, a NUL byte in `keyId`, and `keyId` bytes that fail strict UTF-8 decoding (malformed or unmappable input reported, never replaced);
  - an `ext` whose TLV entries do not consume `extLen` exactly, or that does not parse as the suite requires.
- `keyIdLen` shrinks to one byte (v1 used two), and an empty key ID is no longer allowed (v1 accepts `""`). Manager's configured key ID is only checked for being non-blank today, so writing v2 needs startup validation of 1 to 255 UTF-8 bytes without NUL, and library callers get a format error for longer or empty IDs. This changes nothing for v1, which keeps its own parser.

### 2. Header authentication

The AEAD AAD for v2 is one deterministic byte string:

```
"keynest-seal/v2" (15 ASCII bytes) || header bytes (version..ext, as serialized) || callerAadLen (4, big-endian) || callerAad
```

So every header field is authenticated, including `keyId`, `suite`, `flags` and `ext`. Changing any header byte makes `open` fail. Caller AAD is length-framed, so it cannot be confused with header bytes. An absent caller AAD and an empty one are both encoded as length 0, as in v1.

A successful `open` proves the header is the one that was sealed under that key, against anyone who does not know a key that opens it. AES-GCM is not key-committing: someone who knows two keys can craft one envelope that opens under both, with different plaintexts. That does not matter for suite `0x0001` with a single server-held key. Any suite where several parties hold keys, or users hold their own (the `0x01xx` range), must address key commitment in its ADR.

A successful `open` also does not prove which key is *allowed* to be used: key selection and authorization stay with the caller (Manager's keyring). The `fingerprint` of a v2 envelope covers an authenticated header.

### 3. Suite registry and the extension field

`suite` names the complete construction.

| Suite | Construction | `ext` contents | Status in this ADR |
| --- | --- | --- | --- |
| `0x0001` | AES-256-GCM with a caller-supplied 32-byte key (direct; the v1 construction with an authenticated header) | must be empty | Specified here; the only suite v2.0 implements |
| `0x0101` | Hybrid key wrapping with X25519 + ML-KEM-768. *Illustrative only:* combine both shared secrets with a KDF bound to both encapsulations, the recipient key IDs and the header, then seal with AES-256-GCM. The adopting ADR fixes the construction | one recipient TLV holding both encapsulations | **Reserved**. Defined by the key-custody ADR that adopts it, under D11 |
| `0x0102` | ML-KEM-1024 key wrapping, the same pattern without the classical half | one recipient TLV | **Reserved**, same rule |
| `0x0000` | — | — | Never valid; always refused |
| `0x0100`–`0x01FF` | Other key-wrapping suites | suite-defined | Reserved for future ADRs |
| `0xFF00`–`0xFFFF` | Private or experimental use | — | Never produced by Keynest; always refused by released readers |

`ext` is a list of `type (1) | length (2, big-endian) | value` entries.
- The suite defines which types are allowed, how many of each, and in which order. Anything else is refused.
- Types `0x00`–`0x7F` are defined by suites. `0x80`–`0xFF` are reserved.
- Suite `0x0001` refuses any non-empty `ext`.

A suite is a complete, reviewed construction. Readers never combine algorithms from separate fields, and an unknown suite fails closed instead of falling back. Choosing the hybrid suite later needs no format break, because the version byte, the AAD rule and the TLV space already exist.

**JDK route for the reserved suites (D11).** The adopting ADR decides between two routes:
- standard `javax.crypto.KEM` ML-KEM on Java 24 and later (Java 25 is the LTS);
- a vetted provider on Java 21, while the build supports Java 21.

This ADR does not choose; it only makes either route fit.

### 4. Nonces and limits

- Nonces stay 96-bit and random from `SecureRandom`, as in v1.
- The keyring design must bound the number of messages under one key well below the NIST SP 800-38D limit for random 96-bit nonces (2³² invocations). Rotation is the remedy. No nonce-misuse-resistant mode is introduced here.
- A future suite may define a different AEAD, for example AES-256-GCM-SIV, but only through its own ADR.

### 5. Reading, writing, migration and downgrade

- **Dual read.** Readers accept v1 and v2. The v1 path is unchanged.
- **Writing.** The Manager writes v2 only behind a switch that defaults to v1 until the rollout evidence below exists. The library offers v2 explicitly; its default changes only with the published-API decision (D6).
- **Rewrap migrates.** Rewrapping opens an envelope as v1, with its recorded Manager AAD version (ADR-0006), and seals it as v2. The library `rewrap` never changes the plaintext or the caller AAD.
- **Legacy AAD rows.** Rows with a null `aad_version` (caller AAD = bare `policyId`) keep that weak binding if they are only rewrapped. The Manager migration must therefore also move them to item AAD v1 in the same step: open with the legacy AAD, seal v2 with item AAD v1, and set `aad_version` in the same transaction. Until that migration completes, T05's legacy substitution risk stays open.

**Cross-version substitution.** Moving a nonce, ciphertext and tag from a v1 envelope into a v2 header, or the reverse, fails authentication. The v2 AAD always starts with the 15-byte label `keynest-seal/v2` and contains the header, so it can only equal a v1 caller AAD that starts with those same bytes. Manager item AAD v1 starts with its own domain label (`keynest:vault-item`), and the backup container AAD starts with its magic `KEYNESTB`. The only other v1 AAD Manager has written is the legacy bare `policyId`; policy IDs are not expected to start with that label, and the evidence below must show it. Library integrators choose their own v1 AAD; the library documentation tells them not to start it with `keynest-seal/`.

**Downgrade to v1.** A database writer could replace a v2 envelope with an older v1 envelope of the same item. That envelope still opens, because the caller AAD is unchanged. The defence is a **format floor**:
- Once the migration has moved every row, the operator raises the floor, and v1 envelopes are refused.
- The floor must be outside the database writer's reach. It lives in operator configuration (a startup property or environment variable), not in a database row the same attacker could lower. The Manager refuses to start with the floor raised while any v1 row remains.
- Until the floor is raised, v1 acceptance is a documented residual risk, no greater than today's.

**Not covered: same-format rollback.** A database writer can also replace an envelope with an *older envelope of the same format and item* (for example a previous v2 envelope), which brings back a stale secret. Neither v2 nor the floor detects this. It is the existing T05 residual risk. Fixing it needs a per-item counter or generation bound into authenticated data, which is a separate design.

**Backups and restore.**
- Portable backups (ADR-0012) are not affected. A `.keynest` file wraps the whole native JSON payload in exactly one Seal v1 envelope with the fixed key ID `keynest.backup.v1`, its Seal header is pinned to fixed values, and the 30-byte container header is authenticated as AAD. Container profile 1 stays on Seal v1. A v2 backup would need a new container profile through its own decision.
- Restore (ADR-0014 to ADR-0016) decrypts the backup and reseals each item under the receiving key. Restored items therefore follow the writer switch, like any other write.
- The floor matters for **database** backups: restoring a retained-key database backup taken before the floor was raised brings back v1 rows. The rollout documents that procedure: lower the floor, restore, run the migration again, raise the floor.

### 6. Library API

- The operation names stay `seal`, `open`, `rewrap` and `fingerprint` (ADR-0003). v2 is selected by an explicit parameter or a separate entry point; the exact shape is decided with D6.
- `open` detects the version from the first byte and accepts only versions the caller allows.
- v2 errors are generic. A wrong key, a wrong AAD and a tampered header give the same authentication failure. A malformed header gives a format failure that echoes no bytes or field values. This differs from v1, whose exceptions name the unexpected version and algorithm values; the v1 messages stay unchanged.

### Not decided here

- the keyring, KMS or unseal-at-boot design;
- per-user wrapped DEKs;
- the concrete hybrid construction (HKDF inputs, domain labels, recipient TLV layout);
- the choice of JDK route;
- the published Maven API;
- whether to move from AES-256-GCM to another AEAD.

Each of these needs its own ADR. Those that add public-key use must satisfy D11.

## Consequences

- **Closes the v1 header gap.** The key ID, suite and extensions can no longer be swapped without detection, which the keyring needs before it can select keys by ID.
- **Post-quantum key wrapping can be added without a new format.** It becomes a new suite plus its ADR.
- **Downgrade defence comes later.** It needs a full migration and an operator-raised floor kept outside the database; until then v1 envelopes remain acceptable, as today. Same-format rollback stays an open T05 risk.
- **Envelopes grow.** With suite `0x0001` an envelope grows by exactly 3 bytes for the same key ID (a 7-byte fixed header instead of 4). A hybrid suite would add at least 1,120 bytes plus TLV overhead per recipient, which counts against Manager's 8,192-byte Vault envelope bound (ADR-0014) and must be checked by the ADR that adopts it.
- **Old readers cannot open v2.** Readers older than v2 fail on v2 envelopes, so mixed fleets must roll out readers before writers.
- **Two parsers.** Supporting two parsers means more test surface; the v1 parser is frozen.

## Alternatives considered

- **Keep v1 and add the header to the caller's AAD.** This works for Manager, but it leaves the library format unauthenticated for integrators. It also leaves no room for wrapped-key suites. Rejected.
- **Use an existing container (JWE, COSE, age, Tink keysets).**
  - They are mature and already have post-quantum work in progress, and adopting one remains an option for interchange formats.
  - For the stored-envelope format they add dependencies, larger headers and features Keynest does not need, such as compression, multiple content algorithms and JSON parsing on the read path.
  - ADR-0003 deliberately keeps a small, auditable Keynest envelope.
  - Revisit if a later interchange or sharing feature needs interoperability.
- **Two-byte algorithm and key-wrapping fields instead of one suite.** Independent fields invite insecure combinations and negotiation bugs, while one reviewed suite per construction keeps choices closed. Rejected.
- **A post-quantum-only suite now.** There is no public-key use in stored data yet (T22), so nothing needs it today. It is reserved instead.

## Required evidence before an implementation is accepted

1. **Known-answer vectors.** Today's `SealGoldenVectorTest` round-trips with random nonces; it has no fixed-byte known answers. So:
   - add fixed-nonce v1 known-answer vectors first, through the existing `KeynestSeal(SecureRandom)` seam, and pin them before any v2 code lands;
   - add v2 suite `0x0001` vectors the same way, generated by an independent script (as `scripts/generate-backup-vector.py` does for the backup container), covering empty and non-empty caller AAD, minimum and maximum `keyId`, and empty `ext`;
   - the v1 known answers must stay byte-identical through the whole rollout.
2. **Negative tests:**
   - Flip each header field (version, suite, flags, keyIdLen, each keyId byte, extLen, each ext byte), the nonce, the ciphertext and the tag; each must fail authentication or parsing.
   - Refuse: an unknown suite, suite `0x0000`, private-use suites, non-zero flags, `keyIdLen` 0, a NUL in `keyId`, invalid UTF-8, TLV entries that do not consume `extLen` exactly, truncated or extended lengths, and non-empty `ext` with `0x0001`.
   - **Cross-version:** re-encode a v2 envelope's nonce, ciphertext and tag as a well-formed v1 envelope (algorithm `0x01`, same key ID), and a v1 envelope's as a well-formed v2 envelope; both must fail authentication, not just parsing.
   - Show that no legacy `policyId` written by Manager can start with `keynest-seal/`.
3. **Compatibility:**
   - v1 envelopes still open.
   - Rewrapping v1 to v2 preserves the plaintext and the caller AAD.
   - A rewrapped item still reveals, exports and restores. Export and restore go through the plaintext payload, so restored items are sealed by the writer switch.
   - Legacy-AAD rows move to item AAD v1 during the migration.
   - Mixed v1 and v2 data works during rollout.
4. **Manager rollout:**
   - The writer switch (default v1) is in place.
   - The migration command rewraps in bounded batches, with progress that survives restarts.
   - The floor is operator configuration, not a database value, and startup refuses a raised floor while any v1 row remains.
   - Manager key-ID validation enforces 1 to 255 UTF-8 bytes without NUL before v2 is written.
   - The database-backup restore procedure with a raised floor is documented and rehearsed.
   - A rollback path exists. Old binaries cannot read v2, so the rollout order and the rollback limits are documented.
5. **Threat model:** update T05 for the v1 header gap, the legacy-AAD migration, the downgrade floor and the remaining same-format rollback risk. Record D11 compliance, including key commitment, for each later suite.

## Relationship to other decisions

- **ADR-0003:** extended, not replaced. v1 and its clarification stay in force for v1 envelopes.
- **ADR-0006:** Manager item AAD versions are unchanged and are the caller AAD in v2. The v2 migration is also the key-custody step ADR-0006 expects for legacy null-version rows: they move to item AAD v1.
- **ADR-0012 to ADR-0016:** backup container profile 1 stays on Seal v1. Restore reseals under the receiving key and follows the writer switch. Database-backup restores interact with the format floor as described in §5.
- **D6:** library publication follows acceptance of this ADR and the API decision.
- **D11 and #415:** this ADR provides the crypto-agile header. Each reserved post-quantum or hybrid suite needs its own D11-compliant ADR before use.
