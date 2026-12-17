# Embed the Java libraries

| Library | What it provides |
| --- | --- |
| [`keynest-seal`](../../libs/keynest-seal/) | Versioned AES-256-GCM envelopes, seal/open/rewrap, and Argon2id hashing |
| [`keynest-policy`](../../libs/keynest-policy/) | Schema-backed rule loading and password validation for create, update, rotate, and generate |
| [`keynest-generate`](../../libs/keynest-generate/) | Secure-random generation under those same password rules |

The latest published package is [v0.1.1](../releases/0.1.1.md), distributed as source. Build the libraries with JDK 21 and Maven 3.9 or newer. The [standalone example](../../examples/external-consumer/README.md) provides the install and verification commands. It uses the three public library APIs without starting Manager, PostgreSQL, or a cloud service.

## Contracts

- [Password policy schema](../schemas/password-policy.schema.json) and [default policy](../policies/keynest.default.v1.json)
- [Policy validation decision](../architecture/decisions/ADR-0004-password-policy-schema.md) and [generator category placement](generator-placement.md)
- Policy schema version 2 ([ADR-0030](../architecture/decisions/ADR-0030-policy-interoperability.md) §1) adds `rules.characterSets` (an `allowed` set and up to 8 `required` groups, each made of the classes `upper`, `lower`, `digit`, `special` and `{"custom": "..."}` sets of printable ASCII) and `rules.maxConsecutive` (1 to 16). Version 1 documents cannot use them and behave as before. The validator reports `password.char_not_allowed`, `password.require_set` and `password.max_consecutive`; `PasswordGenerator.generate(policy, length)` picks a length inside the policy's limits. The Manager's account settings use it since ADR-0030 step 2. `PolicyDocumentWriter` writes a runtime policy back as a policy document (version 2 only when character sets or a run limit are set) and checks it by loading it again; `PasswordPolicyLoader.loadLengthBlocklist()` loads the bundled length and blocklist preset, and `PasswordPolicyLoader.characterRules(JsonNode)` reads a `characterSets` object through the schema. Shared test vectors (`libs/keynest-policy/src/test/resources/vectors/password-policy-checks.json`) pin the validator's answers for the browser copy of the checks.
- `dev.keynest.policy.rules.PasswordRulesParser` reads the Password Rules language (the `passwordrules` attribute) strictly: input of at most 2,048 characters, unknown properties, `max-repeating` and `max-sequential` refused with a `PasswordRulesException` code that never echoes the input. `PasswordRulesWriter` writes it back and lists the policy fields it cannot carry. `PasswordRules.toPolicy` builds a version 2 policy that keeps the account's non-conflicting rules and lists those that gave way.
- [Seal envelope, AAD, and buffer handling](../architecture/decisions/ADR-0003-keynest-seal.md)
- [Seal v2 envelope](../architecture/decisions/ADR-0024-seal-v2-envelope.md). `KeynestSeal.sealV2`, `openV2`, `rewrapToV2`, `rewrapV2` and the version-detecting `open(bytes, key, aad, allowedFormats)` implement suite `0x0001`, with an authenticated header and a key ID of 1 to 255 UTF-8 bytes without NUL. This API is provisional until the published-API decision (D6), `seal` still writes v1, and the Manager does not use v2 yet. Malformed v2 input, a version the caller did not allow and a key ID outside the format throw `SealFormatException`; a wrong key, wrong AAD or tampered byte throws `SealAuthenticationException`. Neither message echoes input.
- Do not start your own Seal v1 caller AAD with the bytes `keynest-seal/`. Seal v2 reserves that prefix for its header binding, so cross-version substitution can never authenticate (ADR-0024 §5).
- [Supported toolchain](../architecture/decisions/ADR-0005-java-and-toolchain-policy.md)

For HTTP clients, see the [Manager API reference](../api/README.md). The Manager uses the same library APIs for its own vault.
