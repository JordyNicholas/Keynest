# ADR 0037 — Zero-knowledge study: where Vault items are opened

## Status

**Accepted** — December 22, 2026 (America/Sao_Paulo), #590, owner decision D36 ([roadmap §7](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions)). Proposed the same day. The last of the four "next ADR" items that ADR-0033 §5 listed and the owner accepted with it (D30): passkeys (ADR-0034, built), metadata sealing (ADR-0035, built), recently deleted (ADR-0036, built) and this study. It answers threat-model row **T06** (an API process or host compromise exposes every Vault item, High, accepted MVP limitation), where ADR-0033 said that only opening items in the browser removes the risk and that it "gets a design study first, with the trade-offs, before any decision".

**Owner decision, December 22, 2026 (D36).** Asked whether to accept this ADR with the maintainer's four suggestions, the owner answered: "Accept ADR-0037". So:
1. Keynest stays server-managed for now, and the README, roadmap and threat model keep saying plainly that it is not zero knowledge. T06 stays High, accepted.
2. Full zero knowledge is recorded as a later project, to start only with a store-signed extension or a native app and an outside security review.
3. Opt-in items sealed on the owner's device may be designed as their own ADR after the AI plan.
4. The AI plan is designed for a server-managed Vault, with AI features limited to names, addresses, rules and dates, never secrets.

This is a study, not a build plan. It changes no code. It asks the owner to choose a direction (see [Questions for the owner](#questions-for-the-owner-with-the-maintainers-suggestions)), and any build would be its own ADR. ADR-0033 placed this study in milestone M3.

## Context

Keynest is **server-managed**: the API opens Vault items. The owner's account password is checked on the server (Argon2id), and items are sealed under a per-user data key that the server unwraps with the master key in its state directory (ADR-0026). Sealing protects a stolen database or database backup, and since ADR-0035 that includes item names, addresses and usernames. It does not protect against someone who controls the running API. Nor does it protect against someone who holds the database **and** the state directory, unless the operator turned on unlock at startup (ADR-0026 §2), which also needs an unlock secret, or the state directory copy is a keyring backup, which is encrypted with its own passphrase (ADR-0026 §5). With the keyring off, as on the test deployment, one server-wide key in the environment opens everything (ADR-0006).

"Zero knowledge" (also "end-to-end encrypted") means the server never holds a key that opens items: they are sealed and opened on the owner's device, with a key derived from something only the owner knows. Bitwarden, 1Password, Proton Pass and Dashlane use this model.

### What the server does with an opened item today

| Feature | Needs the server to open | ADR |
| --- | --- | --- |
| Reveal and copy | The password | ADR-0006, ADR-0026 |
| Generate on create or rotate (`generate: true`) | Makes the password, then seals it | ADR-0011 |
| Rules check on save, and site password rules | The password, against the account's or site's rules | ADR-0011, ADR-0030 |
| Vault health report (rules and reuse) | Every password, in memory per request | ADR-0028 |
| The Vault list (every order ends on the label), search, sort, the duplicate check and the restore conflict check | Every item's sealed details, in memory | ADR-0035, ADR-0016 |
| The check that a backup passphrase isn't the account password | The passphrase, against the account password hash | ADR-0031 §4 |
| Encrypted export (`.keynest`) and restore | Opens every item and re-seals it under the backup passphrase, and the reverse | ADR-0013, ADR-0015 |
| Recovery codes: mark one used | The code list | ADR-0031 |
| Keyring rotation, reseal and the Seal and metadata migrations | Unwraps data keys; migrations open rows | ADR-0026, ADR-0024 |
| Expiry reminders, Recently deleted, rollback anchor | No (dates, the policy family and digests only) | ADR-0035, ADR-0036, ADR-0025 |
| BYOK policy explanation (AI) | No (policy text only, never a password) | ADR-0010, ADR-0019 |

The browser companion opens no item: it never fills a field and has no access to the Vault (ADR-0032). So almost every feature an owner sees would move to the device under zero knowledge.

### What zero knowledge protects against, and what it doesn't

A web app's code comes from the same server it protects against. An attacker who controls the API can serve changed JavaScript that copies the owner's key at the next sign-in. So for a **web** client, zero knowledge protects well against:

- a stolen database, state directory and backups together (today, without unlock at startup, that is enough to read every Vault; with zero knowledge, the attacker must guess each owner's password against a deliberately slow function, so the account password rules of ADR-0011 matter even more);
- an operator or host provider who reads data at rest but doesn't change the code;
- a past compromise that ended before the owner signed in again.

It protects only partly against a live, active compromise of the server, because of the code-delivery problem above. Serving Manager Web from a different host than the API helps against an attacker who controls only the API. Code delivered in a store-signed browser extension or a native app closes most of the gap, since the server can't change it. Today's browser companion is neither: it ships as a zip that owners install by hand (store signing is deferred, ADR-0032) and it never touches the Vault.

It doesn't protect against everything even then:

- A malicious server can still drop items, serve an older copy or swap items between places, unless each item is bound to its owner, place and version and the client checks it. Today's rollback anchor (ADR-0025) is held by the server, so only the browser's own check would remain. This is the "no binding" class of attack in the study below.
- Dates, kinds, item counts and when the owner signs in stay visible to the server.

The design is also hard to get right. A 2026 study by ETH Zurich and USI (Scarlata, Torrisi, Backendal, Paterson; USENIX Security 2026) found 25 attacks on the zero-knowledge designs of Bitwarden, LastPass and Dashlane under a malicious server, ranging from integrity loss to full Vault recovery, mostly through key escrow and recovery features, item-level encryption without binding, sharing and backward compatibility with older formats. A zero-knowledge Keynest would need the same care, and an outside review before anyone relied on it.

## Options

### A. Stay server-managed, and say so plainly

Keep today's design. Keep hardening the server side (keyring, rollback anchor, sealed details, sessions) and keep the honest disclosure in the README and roadmap: Keynest is not zero knowledge, and someone who controls the running API or holds the database with the state directory can read Vaults.

- **For:** no change to any feature; a forgotten password doesn't lose the Vault; fits self-hosting, where the operator is often the owner.
- **Against:** T06 stays High, accepted. Keynest can't make the claim most managers make, which matters if it's offered to people who don't run their own server.

### B. Full zero knowledge (client-side Vault)

The owner's device signs in with OPAQUE (RFC 9807, an augmented PAKE, so the server never sees the password or a reusable hash of it). OPAQUE itself runs a slow key function, Argon2id in WebAssembly in the browser, and gives the device an export key. The device wraps a per-user Vault key with that export key, and seals and opens items with WebCrypto under the Vault key. The server stores and syncs ciphertext and dates.

OPAQUE is elliptic-curve public-key cryptography, so roadmap D11 applies: there is no standard post-quantum OPAQUE yet, so the ADR that builds it would record the classical choice and what would trigger a move. Phones also limit how much memory Argon2id can use in a browser, which limits how slow each guess can be made.

What it takes:

- Every feature in the table moves to the client: reveal, generate, rules checks, the health report, the list order, search, the duplicate and restore checks, export and restore, recovery codes. The backup-passphrase check against the account password can't run on the server at all. The server keeps expiry reminders, Recently deleted, the anchor and sessions.
- A forgotten account password loses the Vault, unless the owner saved a recovery key at setup. Today a forgotten password doesn't make items unreadable, because keys aren't derived from it, and an operator could set a new password hash by hand (Keynest has no supported reset yet); that would no longer help.
- Existing Vaults move once: at the owner's first sign-in after the upgrade, the server opens each item one last time, the browser seals it again on the device, then the server deletes its copy of the data key. Until every owner has done this, both paths run, and an owner who never signs in again stays server-readable. Database and keyring backups taken before the move stay readable with the old keys.
- Keyring rotation, the Seal and metadata migrations and the vault floors no longer reach item contents; new formats need client-side migrations.
- The web client still has the code-delivery gap. A signed client is needed for the strongest claim: a future store-signed extension with its own trust-boundary ADR, or a native app.
- An outside security review before release.

- **For:** T06 drops to Medium or Low for data at rest; Keynest can make the standard claim, with care.
- **Against:** the largest change in the project, many ADRs and months of work; slower lists and health reports on large Vaults; account recovery becomes the owner's job; most of today's server work is redone in the browser; the server still sees dates, counts and activity.

### C. Opt-in client-sealed items (a middle step)

Keep the server-managed Vault, and add an item kind (or a per-item switch) that the browser seals with a separate passphrase the owner keeps, which the server never sees. The server stores it as an opaque blob with a label the owner chooses, and dates.

- **For:** the owner can protect a few critical secrets (a recovery phrase, a master password for something else) against the server today, with a small change; the rest of Keynest keeps working.
- **Against:** those items get no generate, no rules check, no health report, no search inside, and a forgotten passphrase loses them; two kinds of protection in one Vault need clear wording; it doesn't lower T06 for ordinary items.

## Effect on the AI plan

The owner asked to design the AI plan next. Whatever the direction, AI features must never see passwords or other secrets, so they can only use metadata, rules and dates. Under option A they can run on the server against opened details (names, addresses), within that limit. Under option B the server can't read item names either, so AI features would have to run on the device or on what the owner chooses to send. Choosing the direction first keeps the AI plan from being designed twice.

## Decision

Keep Keynest server-managed for now (option A), say so plainly, and record that full zero knowledge (option B) is a later project that needs a store-signed client or native app and an outside review first. Optionally, design option C as a small ADR once the AI plan is designed, if the owner wants a way to protect a few secrets from the server sooner.

## Questions for the owner, with the maintainer's suggestions

1. **Keep Keynest server-managed for now**, with the honest disclosure kept in the README, roadmap and threat model (T06 stays High, accepted). Suggestion: yes. Option B is far larger than anything built so far and changes how every feature works.
2. **Record full zero knowledge as a later project**, to start only with a store-signed extension or a native app and an outside security review. Suggestion: yes.
3. **Opt-in client-sealed items (option C)**: design it as its own ADR after the AI plan. Optional. Say yes only if you want a few secrets hidden even from your own server; it is the cheapest way to do that.
4. **Design the AI plan for a server-managed Vault**, with AI features limited to metadata, rules and dates and never secrets. Suggestion: yes.

## Consequences

- Under the suggested answers, nothing in the code changes, and the README, roadmap and threat model keep saying that Keynest is server-managed, not zero knowledge.
- The AI plan is designed for a server-managed Vault, so its features may use names, addresses, rules and dates, but never secrets.
- A later zero-knowledge project starts from this study's list of features that move, its migration notes and the attack classes in the cited study.

## Threat model

- **T06** stays High, accepted, under option A (D36). Its row cites this ADR. Option B would lower it; option C would not, but would let an owner keep chosen items out of reach.
- No other row changes.

## References

- ADR-0033 §5 (T06 plan), ADR-0026 (keyring), ADR-0035 (sealed details), ADR-0032 (browser companion), ADR-0028 (health report).
- M. Scarlata, G. Torrisi, M. Backendal, K. G. Paterson, [Zero Knowledge (About) Encryption: A Comparative Security Analysis of Three Cloud-based Password Managers](https://www.usenix.org/conference/usenixsecurity26/presentation/scarlata), USENIX Security 2026 ([ePrint 2026/058](https://eprint.iacr.org/2026/058)).
- [RFC 9807: The OPAQUE Augmented Password-Authenticated Key Exchange (aPAKE) Protocol](https://www.rfc-editor.org/rfc/rfc9807.html), July 2025.
