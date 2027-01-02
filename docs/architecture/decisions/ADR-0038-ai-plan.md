# ADR 0038 — The AI plan: policy help first, then agent access with human approval

## Status

**Accepted** — December 22, 2026 (America/Sao_Paulo), #591, owner decision D37 ([roadmap §7](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions)). Proposed the same day. Asked for by the owner on December 22 ("start designing the AI plan based on the ideas we had and the latest research"), after the zero-knowledge study (ADR-0037, D36) chose a server-managed Vault and limited AI features to names, addresses, rules and dates, never secrets. It builds on the [idea catalog](../../design/ideas/CATALOG.md), the December 22 market research, roadmap Phases 9 and 10, and the accepted AI boundaries in ADR-0010, ADR-0019 and ADR-0020.

**Owner decision, December 22, 2026 (D37).** Asked whether to accept this ADR with the maintainer's four suggestions, the owner answered: "Accept ADR-0038". So:
1. The order is policy help, the owner's own model, `keynest run` with scoped tokens, read-only MCP tools, then grants approved with fresh proof, each with its own ADR or build PR and his yes.
2. Step 1 is designed next as described, with its ADR-0019/0010 amendment for the pasted-text field.
3. No Vault names, addresses or usernames go to any provider under this plan.
4. The companion keeps not filling fields.

This is a plan, not a build. It orders the AI and agent work and fixes the rules every step keeps. Each step that changes code gets its own ADR or build PR and the owner's yes before it merges.

**Amended by [ADR-0041](ADR-0041-saved-ai-keys.md) (owner decision D41, December 28, 2026).** The owner's own key may now also be saved, sealed and confirmed once per browser session, so "for one request" has one exception and "Stored provider keys" is done. Agent access and `keynest run` may not use a saved key.

**Amended by [ADR-0043](ADR-0043-keynest-run.md) (owner decision D43, December 31, 2026).** Step 3, `keynest run`, is designed there and may be built before the owner's own model is finished.

**Amended by [ADR-0044](ADR-0044-read-only-agent-tools.md) (owner decision D44, December 31, 2026).** Step 4 is designed there, on the MCP specification of 2026-07-28, also answering 2025-11-25, and adds websites' published password rules to what an agent may read, a part that the owner's question didn't spell out (see its Status).

**Order changed (owner decision D45, December 31, 2026).** A helper for breach notices, from [the ranked list](../../design/ai/next-features.md), is built ahead of the accepted order. Work already under way on AI providers and `keynest run` continues beside it. It is designed and built in [ADR-0045](ADR-0045-breach-helper.md).

**Amended by [ADR-0047](ADR-0047-agent-access-you-approve.md) (owner decision D48, January 2, 2027).** Step 5 is designed there. Only a passkey approves; the two-step code that step 5 also allowed is dropped. An agent asks for a command the owner wrote down, and a helper on the owner's computer runs it with the login. The stored plan has the RFC 9396 shape; the agent asks with an MCP tool. Building and trying it with made-up logins comes before the independent review, real logins only after it.

## Context

### What Keynest has today

- **One AI feature:** an explanation of a built-in password policy (ADR-0010), off by default, with the owner's own provider key used for one request and never stored (BYOK), through one registered adapter (OpenAI). It sends only the policy's numbers and flags. The roadmap says plainly that it "could be static text".
- **The deterministic tools AI would sit on, all built:** the health report with the rules check and reuse (ADR-0028, IDEA-001), site password rules with a strict Password Rules parser and writer in `libs/keynest-policy`, change-password links and the length-and-blocklist preset (ADR-0030, IDEA-006, IDEA-022), the item's own rules field on the add and edit forms (ADR-0032 §4), credential kinds and factor separation (ADR-0031, IDEA-020, IDEA-021), the browser companion (ADR-0032, IDEA-005), passkeys and two-step sign-in as fresh proof (ADR-0029, ADR-0034), and durable security events (ADR-0027).
- **The agent boundary, accepted but unbuilt:** ADR-0020 starts agents with read-only tools that return built-in policy rules and status, never Vault data, through MCP with OAuth; grants, leases and writes come later with a human approval bound to an exact plan.

### What the market research found (December 22)

- Every product now uses one pattern for agents: the agent asks, a person approves, and the secret goes into a child process, a browser field or an outbound request, never into the model. 1Password, Bitwarden, Keeper, Doppler and Infisical all ship a version.
- MCP servers split: HashiCorp Vault's and Doppler's can return secret values; 1Password's returns names only. ADR-0020 is already on the safe side.
- Agent identity is becoming standard: RFC 9396 `authorization_details` for exactly what was approved, and the MCP authorization spec of 2025-11-25 for how agents get tokens.
- Still open, as far as the research found: password policy as data that a model proposes and a deterministic engine checks; self-hosted agent controls that work with your own model; published tests proving the agent surface never returns a secret; rotation generated from the site's own rules; decoy items tied to agent grants.

### The rules every step keeps

These are the catalog's standing constraints and ADR-0019/0020, restated so a build ADR can't drift:

1. **The person decides.** A model proposes; the person applies. No model output saves a policy, grants access or changes the Vault.
2. **Secrets never reach a model.** No Vault password or secret, backup passphrase, session, provider key or recovery code enters a prompt, a tool result, a log or an error. A test proves it for each feature.
3. **Two parsers before a person sees a proposal.** A proposed policy must parse as Keynest policy JSON and round-trip through the Password Rules language, or it is discarded.
4. **No Vault names, addresses or usernames go to a provider** under this plan. This is stricter than ADR-0037 (D36), which allows AI features to use names and addresses: the plan doesn't need them, and the roadmap's metadata boundary still requires its own ADR, with explicit selection and redaction, before any are sent.
5. **Off by default, BYOK, bounded.** Each AI feature is off until the operator turns it on, uses the owner's own key for one request where a key is needed, and keeps ADR-0010's size, time, rate and no-retry limits.
6. **Every agent transport joins the default-deny route inventory** (or an equal reviewed gate) before it can be turned on.

## Decision

Build in five steps. Steps 1 and 2 are Phase 9 (milestone M2, Track B). Steps 3 to 5 are Phase 10 and C8 (milestone M3), and none of them is turned on by default before the independent security review that M3 requires.

### Step 1. Policy help (Phase 9 first slice)

The stuck moment: a website states its password rules in prose, Keynest generates a password the site then refuses, and the owner can't easily turn that prose into rules.

1. **Rules from text (IDEA-004).** On the add and rotate forms, beside **This website's own password rules**, the owner pastes the site's rule text and presses **Suggest rules**. Keynest shows what will be sent (the pasted text only, not the item's name or address) and which provider. The model returns one Password Rules string. Keynest parses it with the ADR-0030 parser into policy JSON, writes it back with the ADR-0030 writer and requires the same rules, checks the policy, and shows the result in plain words with what changes from the rules in force, flagging anything weaker than the account rules or the length-and-blocklist preset. The owner saves it, edits it or throws it away. Nothing is saved by the model. Without AI, the field still takes a rules string typed by hand.
2. **Impact preview (IDEA-002), no AI.** Before the owner saves stricter account rules, Keynest counts how many saved items would fail them, by reason, through the health report's check. It never saves itself.

Pasted text is a new kind of data for Keynest's AI (ADR-0010 allows no free text, and ADR-0019 says user free text needs a separately approved projection), so step 1's build ADR amends ADR-0019 and ADR-0010's scope to approve exactly this: one free-text field, shown word for word on the disclosure screen, sent through the existing server adapter. Before sending, the browser refuses text that contains the form's password or username. Keynest never fetches the site's page (IDEA-R05). The build brings ADR-0019's evidence table and M2's adversarial tests for the proposal flow.

The field's existing limits stay: it is for website-password items on `https` sites that aren't in the pinned list, it applies only with **Use websites' own rules** on, and new rules take effect with a new password.

Bounds: the pasted text at most 2,048 characters, the model's answer at most 1 KiB and one rules string; anything else is discarded with a plain message. The prompt tells the model the text is data, but the safety comes from the parsers, not the prompt: whatever the text says, the worst outcome is a wrong rules string that the owner sees before saving.

**Success test** (roadmap Phase 9): on a fixed set of real site rule texts, measured with and without the suggestion, it must shorten the time to correct rules. If it doesn't, Keynest keeps the hand-typed path and doesn't add more AI surface.

### Step 2. Your own model (local or OpenAI-compatible adapter)

The privacy difference from vendor-cloud assistants: a self-hoster can point Keynest at a model they run, so no prompt leaves their network.

- The operator, not the owner, sets one destination (an OpenAI-compatible endpoint, for example a local model server), its model name and whether a key is needed. Owners pick it by provider ID, as today.
- This needs the destination-binding design ADR-0019 asks for before any non-registered provider: exact origin, no redirects, no inherited proxy, and a private-network destination only when the operator names it explicitly. It is its own ADR.
- BYOK stays the default for public providers; a local destination may need no key. The operator never stores a provider key (ADR-0019 forbids a server-wide one); if the local server needs a key, the owner supplies it per request.
- Step 2 starts only if step 1 passes its success test, because roadmap Phase 9 adds a second provider only after the first use is proven.

### Step 3. `keynest run` with scoped tokens (C8)

The common agent pattern, for developer and CI use: a command runs with chosen secrets put into its environment, and the secret never appears in output.

- First, amend ADR-0020 to allow a scoped token before MCP (roadmap D4).
- Tokens are read-only, expire, can be revoked, and are bound to chosen items or a credential kind (Keynest has one Vault per owner, so it needs a narrower unit than a vault). Each use is a security event naming the token and owner, never the value.
- The guide copies the honest warning that other processes of the same user can read a process's environment.
- `keynest run` is for people and CI. A token given to an agent gives that agent the secrets the token covers, because Keynest can't stop the chosen command from printing them; the guide says so, and step 3 adds its own threat-model row for these tokens. Agents get secret-free access through steps 4 and 5.

### Step 4. Read-only MCP tools (Phase 10 first surface)

ADR-0020's first surface, built to the MCP 2025-11-25 authorization spec: built-in policy rules and capability status only, never Vault values, names or counts. An adversarial test suite, published in the repository and runnable by anyone, shows that no tool output, log or error contains a secret (the research found no vendor that publishes one).

### Step 5. Grants approved with fresh proof (ADR-0020, IDEA-019)

Per-task access an agent asks for and the owner approves in Manager Web with a passkey or a two-step code, shaped as RFC 9396 `authorization_details`, with a receipt the owner can read and one-press revoke. The audit names the agent and the owner who approved. Its own ADR, after step 4.

### Experiments, each behind a flag and its own ADR

These are ADR-0020's later hypotheses and roadmap Phase 10 (b) and (c):

- **Guided change after agent use:** a new password that meets the site's stored rules, with the site's change-password link, confirmed by the owner.
- **Decoy items tied to grants:** an owner plants a decoy login and gets an alert when any grant touches it.

### Not in this plan

- **The companion filling a field.** It reads a page but never fills a field (ADR-0032 §1), and IDEA-R03 rejects a model filling the password field. A fill the owner approves is not a model filling, but it changes the companion's trust boundary and would need its own ADR and the owner's decision.
- **Chat over the Vault, or AI reading item names** (IDEA-R04, rule 4).
- **A narration-only AI product** (IDEA-R06): narration may accompany a deterministic result, never replace it.
- **Stored provider keys** (Phase 9 says this needs a separate security-reviewed ADR).

## Questions for the owner, with the maintainer's suggestions

1. **The order:** policy help, your own model, `keynest run`, read-only MCP tools, then grants, each with its own ADR or build PR and your yes. Suggestion: yes. It leads with the gap no one else fills and costs no secret risk, then adds the common agent pattern in small standard steps.
2. **Step 1 as described:** rules from pasted text with both parsers and a diff, plus the impact preview without AI, off by default, BYOK, with the success test deciding whether AI grows. Its build ADR amends ADR-0019 and ADR-0010 to allow that one pasted-text field. Suggestion: yes, and design it next.
3. **No Vault names, addresses or usernames to any provider** under this plan. Suggestion: yes; it keeps T07's boundary and the AI features don't need them.
4. **The companion keeps not filling fields** for now. Suggestion: yes; revisit only if you want it, as its own ADR.

## Consequences

- Keynest's first visible AI work is policy help that also works without AI, which fits self-hosting and makes the success test the gate for more AI surface.
- The agent work follows the industry pattern but stays self-hosted, open source and tested in public, which is where the research found room.
- Each step is small and separately approved; nothing reaches agents before the M3 security review.

## Threat model

- **T07** (the roadmap's metadata boundary cites it): unchanged; rule 4 keeps names, addresses and usernames away from providers.
- **T16** (an AI, provider or agent feature leaks secrets or gets authority): unchanged by this plan, which builds nothing. Step 1 sends only the pasted rules text to the owner's chosen provider, named on the disclosure screen, and the two parsers bound what any answer can do. Each build ADR updates T16 with its own evidence, and steps 3 to 5 bring ADR-0020's adversarial tests.

## References

- [Idea catalog](../../design/ideas/CATALOG.md): IDEA-001, 002, 004, 005, 006, 019, 020, 021, 022, R02, R03, R04, R05, R06.
- [Roadmap](../../contributing/project/roadmap.md) Phase 9, Phase 10, C8, D4, M2 and M3.
- [ADR-0010](ADR-0010-ephemeral-byok-policy-explanation.md) (ephemeral BYOK explanation), [ADR-0019](ADR-0019-ai-egress-boundaries.md) (AI egress), [ADR-0020](ADR-0020-agent-trust-boundaries.md) (agent trust boundaries), [ADR-0027](ADR-0027-shared-security-state.md), [ADR-0028](ADR-0028-vault-health-report.md), [ADR-0029](ADR-0029-manager-second-factor.md), [ADR-0030](ADR-0030-policy-interoperability.md), [ADR-0031](ADR-0031-credential-kinds.md), [ADR-0032](ADR-0032-browser-companion.md), [ADR-0034](ADR-0034-passkeys.md), [ADR-0035](ADR-0035-metadata-sealing.md), [ADR-0037](ADR-0037-zero-knowledge-study.md).
- Market research, December 22, 2026: [Keynest AI and agent security](https://claude.ai/artifact/YCEBTTbJ2FQA71PCAuV6Ed) (vendor claims as read that day; no product tested).
- [MCP authorization specification, 2025-11-25](https://modelcontextprotocol.io/specification/2025-11-25/basic/authorization); RFC 9396 (OAuth 2.0 Rich Authorization Requests).
