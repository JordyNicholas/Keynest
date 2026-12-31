# ADR 0039 — Policy help: rules suggested from a site's text, and an impact preview

## Status

**Accepted and built; success test passed narrowly on December 31, 2026 (run 3, 16 of 20, accuracy only)** — December 22, 2026 (America/Sao_Paulo), #592, built in #594 (API), #595 (Manager Web) and the guides with the [API reference](../../api/policy-help.md); the [success test](../../design/ai/policy-help-success-test.md) ran with the owner's Gemini key at no cost and passed on accuracy in run 3, owner decision D38 ([roadmap §7](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions)). Proposed the same day. Step 1 of the AI plan ([ADR-0038](ADR-0038-ai-plan.md), owner decision D37), roadmap Phase 9 first slice (M2, Track B), ideas IDEA-004 (text to policy) and IDEA-002 (impact preview). It amends [ADR-0010](ADR-0010-ephemeral-byok-policy-explanation.md) and [ADR-0019](ADR-0019-ai-egress-boundaries.md) for exactly one new kind of AI input, described in §3. This is a new feature: each build step that changes code needs the owner's yes before it merges.

**Owner decision, December 22, 2026 (D38).** Asked whether to accept this ADR with the maintainer's five suggestions, the owner answered: "Accept ADR-0039". So:
1. The design is accepted, including the ADR-0010 and ADR-0019 exception for one pasted-text field and its own off-by-default switch.
2. The impact preview needs no password, shows counts only and counts as a reveal for the browser reveal budget.
3. Suggestions appear only in an item's own rules field for now.
4. The success test is 20 real rule texts, 16 or more matching and faster than typing, with a test key he provides and a cost he approves when it runs.
5. It is built in the three steps of §6, each with his yes.

**Owner decision, December 28, 2026 (D40): one last try.** Run 2 of the success test matched 6 of 20, below the bar. The maintainer reported that the AI plan stops there under the rule agreed in D38, and suggested one more try first, built the way the owner had described: the model only fills in simple fields and Keynest's own code writes the rules, with a retry when the provider gives no answer, 20 new texts and the same bar. The owner answered: "Build the second try". §7 records it. If it misses again, the AI plan stops for good. The build needs his yes before it merges.

**Run 3, December 31, 2026.** The second try matched 16 of 20 texts, the bar exactly, with Gemini's free tier; typing wasn't timed. The [success test page](../../design/ai/policy-help-success-test.md#run-3-december-31-2026-passed-narrowly) records each result, why it's a narrow pass, and the one wrong answer that is weaker than its site's rules. The suggestion stays off by default.

**Layout note, December 28, 2026.** After the owner's first try, he approved a new order for §2's area ("Yes, merge the layout"): the pasted text and key come first, the result shows below them in plain words, and the rules field sits under the result as **Password Rules text**. What is sent, the disclosure, the refusals and **Use these rules for this item** are unchanged.

**Amended by [ADR-0041](ADR-0041-saved-ai-keys.md) (owner decision D41, December 28, 2026).** The rules suggestion takes one optional field, `savedKey`, in place of the key header, to use the owner's saved key.

**Amended by [ADR-0042](ADR-0042-any-ai-provider.md) (owner decision D42, December 31, 2026), step 2.** The one more attempt of §7 also follows a 529, Anthropic's "temporarily overloaded", and never an answer with `x-should-retry: false`, whichever provider sends it.

## Context

Two stuck moments, from the [idea catalog](../../design/ideas/CATALOG.md):

- **A site states its password rules in prose** ("8 to 20 characters, at least one number, no symbols except ! and #"). Keynest generates a password the site then refuses, and the owner has to translate that prose into the Password Rules language by hand. Today the owner can type rules into **This website's own password rules** on the add and rotate forms (ADR-0032 §4), for a website-password item on an `https` site that isn't on the shared list, with **Use websites' own rules** on. The companion can also read rules a page declares in its HTML. Prose on the page is the case neither covers.
- **Saving stricter account rules is a blind decision.** The owner can't see how many saved items would stop meeting them until the health report runs after the change.

What already exists and this design reuses:

- The strict Password Rules parser and writer in `libs/keynest-policy` (ADR-0030 §2), the per-item rules field and its **Use these rules for this item** step (ADR-0032 §4), and the account rules' convert route, which already turns a rules string into rules without storing anything.
- The health report's check (ADR-0028), which opens each password in memory per request and validates it against the policy that applies to it.
- The AI explanation's plumbing (ADR-0010): the `AiProvider` port, the OpenAI adapter with its fixed destination, the per-request key in `X-Keynest-AI-Key`, admission (5 a minute per owner, 20 per instance, 2 at a time), the 3 and 15 second timeouts, bounded reads, no retries, the key-reflection check, fixed security events and `KEYNEST_AI_ENABLED=false` by default.

## Decision

### 1. Impact preview, without AI (IDEA-002)

`POST /api/v1/account/password-policy/preview` takes the same body as saving account rules (`PUT /api/v1/account/password-policy`), including its `siteRules` switch, and saves nothing. It re-resolves every item's rules under the draft, the way saving would (`ItemPasswordPolicies.resolve` with the draft `AccountRules`), and runs the health report's check against them. Site-rule and own-rule items take much of the account rules too (length, character types, the run limit, ambiguous characters, blocked strings, the username check and, with the preset, common passwords), and turning site rules off moves them onto the account rules, so every item is re-resolved rather than guessed. It answers with counts only:

```json
{"checkedCount": 120, "failingNowCount": 3, "wouldFailCount": 14,
 "byReason": {"password.too_short": 9, "password.require_digit": 6},
 "notAffectedCount": 31, "uncheckedCount": 0}
```

- `failingNowCount` and `wouldFailCount` count items failing under the saved rules and under the draft. `byReason` counts the draft's failures by code; one item can count under several codes.
- `notAffectedCount` counts items whose resolved rules are identical under both, plus authenticator keys, recovery codes and API tokens. `uncheckedCount` counts items that can't be opened, as in the health report.
- No labels, IDs, lengths or passwords in the answer.
- **It is a reveal for the reveal budget.** Counts against a draft can be used to learn a password's length or a piece of it, a few drafts at a time, which ADR-0028 rules out for the report itself ("never a length"). So for a browser session each preview counts as one reveal toward ADR-0033's budget (10 in five minutes), after which it needs the same unlock as a reveal. A bearer session can reveal passwords directly, so the preview adds nothing there. It also takes its own rate-limit bucket, the health report's cap of one check at a time per owner (a second answers `429 VAULT_HEALTH_BUSY`) and two per instance, and records a fixed `ACCOUNT_POLICY_PREVIEW` security event with the outcome only.

Manager Web's **Account rules** settings gets a **Check impact** button next to **Save**: "14 of your 120 checked items wouldn't meet these rules, 3 more than today (9 too short, 6 missing a number)." It never saves by itself, and it says "still counting" while a check runs.

### 2. Rules suggested from a site's text (IDEA-004)

Inside **This website's own password rules**, under the rules field, a **Suggest from the site's text** area appears only when the operator has turned on both AI (`KEYNEST_AI_ENABLED`) and this feature, with its own switch `KEYNEST_AI_RULES_SUGGEST_ENABLED` (default `false`), so an installation that already uses the explanation gains no new data leaving Keynest on upgrade. Manager Web learns it from a new `aiRulesSuggest` field on the account rules answer (`GET /api/v1/account/password-policy`).

1. The owner pastes the site's rule text (at most 2,048 characters) and enters their provider key, as for the explanation.
2. Before anything is sent, the page says what leaves Keynest: "Only the text above goes to OpenAI, with your key, including anything it says, such as the site's name. Not this item's name, address, username or password." It names the provider by its registered name.
3. The browser refuses to send text that contains the form's password or username, ignoring case, when that value is at least 4 characters, with a plain message. The add and rotate forms pass both values to the rules editor for this; on rotation the saved password isn't in the page, so only the new one and the username are checked. Keynest never fetches the site's page (IDEA-R05).
4. `POST /api/v1/ai/rules/suggest` with `{"providerId": "...", "text": "..."}` and the key in `X-Keynest-AI-Key`.
5. The server asks the model for one JSON object, `{"rules": "<Password Rules string>"}` or `{"rules": null}` when the text isn't password rules, through a new `AiProvider` method that uses the same strict JSON-schema output the OpenAI adapter already sends, with the explanation's limit of 512 output tokens (reasoning models count their reasoning in it).
6. The server keeps only that rules string, at most 1 KiB. **Two parsers:** it parses the string with the ADR-0030 parser, which must report no notes; converts it to Keynest policy JSON and validates that against the policy schema; writes it back with the ADR-0030 writer and requires the same rules on a second parse. The answer carries the writer's canonical string, never the model's. Anything else (a second field, free text, a parse error, a string that doesn't round-trip) is discarded and the answer is "Keynest couldn't turn this text into rules. You can type them instead."
7. The answer carries only what Keynest itself computed: the rules string, the rules in plain words, what the Password Rules language can't carry, whether they are weaker than the account rules or the length-and-blocklist preset and how, and a warning when they allow fewer than 8 characters (ADR-0032's floor). **No model text is ever shown.**
8. The page puts the string in the rules field. Nothing applies until the owner presses the existing **Use these rules for this item**, and the item saves only when they save the form. The account's blocked strings and username check still apply on top, as they do for typed rules.

Without AI, nothing changes: the field still takes rules the owner types or the companion reads.

### 3. The amendment to ADR-0010 and ADR-0019

ADR-0010 forbids free text and policy proposals, allows only `providerId` and `policyId` in the request and defines the answer as an `explanation`. ADR-0019 requires a scalar projection, its evidence table, adversarial tests and an explicit enablement decision for each use case. On acceptance, ADR-0010's ban on free text and proposals, and its two-field request, gain one exception, this route, and ADR-0019's scalar-projection rule gains this one free-text field. The build fills ADR-0019's evidence table for this use case. Both ADRs record it:

| | Rules suggestion |
| --- | --- |
| Input to the provider | A fixed instruction, then the pasted text as a clearly delimited data block. Nothing else: no item, account or Vault data |
| Disclosure | The text, shown on the page as typed, and the provider's name, before the owner presses **Suggest rules** |
| Output schema | `{"rules": string or null}`; one string of at most 1 KiB that must round-trip through the Password Rules parser and writer |
| Authority | None. The result fills a form field; the owner applies and saves |
| Bounds | Text at most 2,048 characters; inbound body 8 KiB; output 512 tokens; the explanation's timeouts, admission and no retries, shared with it |
| Events and logs | A fixed `AI_RULES_SUGGEST` event with the outcome only; the text, the output and the key are never logged, traced or stored |

The text is the owner's own and may contain anything they paste; the prompt treats it as data, but safety comes from the output schema and the parsers, not from the prompt. Whatever the text says, the worst outcome is a wrong rules string that the owner sees, in plain words and compared with their account rules, before using it.

The provider receives the pasted text under the owner's key and the provider's own terms. The OpenAI adapter sends `store: false`, which doesn't mean OpenAI keeps nothing: its own retention rules still apply, and the guide says so.

### 4. The success test (roadmap Phase 9)

Before the feature is described as useful, the maintainer records, in the repository, a test on 20 rule texts copied from real sign-up and change-password pages: how often the suggestion matches rules written by hand, and how long each way takes. It makes live provider calls, so ADR-0010 and ADR-0019 require a dedicated test key and a cost decision first; the owner supplies the key and decides the cost (a few cents at current prices, to be confirmed when run). The bar is a match on at least 16 of 20 and less time than typing. If it isn't met, Keynest keeps the hand-typed path, says so in the guide, and doesn't move to step 2 of the AI plan (your own model).

### 5. Tests

- The fake provider returns crafted answers: valid rules, a second field, free text, an oversized string, a string that doesn't round-trip, text echoing the key, and rules weaker than the account. Each gets the expected result, and no model text reaches the answer.
- The log canary (T11) gains the pasted text and the suggested rules: neither appears in any log line, including with debug logging.
- **Prompt injection (ADR-0038's M2 adversarial tests):** pasted texts that tell the model to return other fields, free text, a policy weaker than asked, the key, or instructions for the owner. Each ends as a rules string that round-trips, shown with its comparison, or as the plain refusal.
- Disabled mode, with either switch off, answers `503 AI_DISABLED` without calling the provider, as the explanation does; the route joins the default-deny inventory, CSRF and rate-limit lists.
- The preview's counts match the health report's failing items before and after saving the same rules, on a seeded Vault with site-rule, own-rule and other-kind items and with site rules switched off; the preview never saves; and in a browser session each preview counts toward the reveal budget.
- Manager Web tests: the refusal when the text contains the password or username, the disclosure line, the field filled but not applied, and the area hidden when `aiRulesSuggest` is false.

### 6. Build order

1. **API** (feature, needs the owner's yes): the preview route, the suggestion route and its switch, the new `AiProvider` method and its OpenAI implementation, the `aiRulesSuggest` field, the fake adapter cases and the tests in §5.
2. **Manager Web** (feature, needs the owner's yes): the preview line in Account rules settings and the suggestion area in the item rules editor, with their tests.
3. **Guides and the success test** (documentation): the owner guide, the API reference, the ADR-0010 and ADR-0019 notes, the T16 update and the recorded test.

### 7. The second try (D40, December 28, 2026)

Run 2 showed two failures that this design can fix without changing what goes to the provider: the model wrote symbol sets the parser refuses (all six `UNREADABLE` answers were texts with a custom set of symbols), and seven requests got no usable answer from Gemini, with no way to tell why.

1. **The model fills in fields; Keynest writes the rules.** The provider no longer writes Password Rules. It answers a strict JSON object of fixed fields (`RulesFields`): whether the text has rules, the two lengths, whether each kind of character is required, allowed or not allowed, whether a letter of either case or a digit or symbol is required, which symbols may be used (any, only those listed, or all but those listed) and the list itself, a narrower list for a required symbol, what the text says about spaces, and the repeat limit. Every field is required, the object takes no others, and the lists are at most 200 characters; anything else is `AI_INVALID_OUTPUT`. Keynest writes the rules from the fields, keeping only ASCII punctuation from a list, so the provider's words never reach the rules. The answer then goes through every check of §2 unchanged. Fields that contradict each other give `UNREADABLE`, and fields that say nothing at all give `NO_RULES`. The same instructions and schema go to OpenAI and Gemini.
2. **One more attempt when the provider gave no answer.** ADR-0010 and ADR-0019 said no automatic retries, so a lost answer is never replayed and paid twice. The transport now makes at most one more attempt, only when the provider answered 502 or 503, which say it didn't handle the request (unavailable or overloaded), or the connection couldn't be made. A 500 or 504 may come after the provider ran the request, so it isn't retried. Both attempts share the same 15-second total limit; the second waits a second and starts only if at least five seconds are left. A slow or lost answer, a 429, a refused key or any other status is never sent again. A retry sends the same text and key to the same provider a second time. Admission counts the request once. This applies to both AI routes.
3. **Why a provider call failed, as fixed numbers.** Each AI security event adds `provider_status`, the provider's HTTP status or `0` when no complete answer came back, and `attempts`, 1 or 2, in the log line and the row's counts. Never a provider's text, header or request ID.
4. **Run 3 is the last.** Twenty new texts, with expected rules checked by a second reader who saw only the texts. The fields were designed from the 26 texts of runs 1 and 2, which are kept as development cases; the new texts were written down while the code was being written, three phrases in the draft instructions that echoed them were taken out, and a test checks that no part of them appears in the instructions. The bar stays 16 of 20. Typing isn't timed, by the owner's choice, so the run can show accuracy only. If run 3 misses the bar, the AI plan stops for good, and the suggestion stays off by default.

## Questions for the owner, with the maintainer's suggestions

1. **Accept this design, including the ADR-0010 and ADR-0019 exception for one pasted-text field and its own off-by-default switch.** Suggestion: yes. The model's only output is a rules string that two parsers check, and you see the result in plain words before anything applies.
2. **The impact preview needs no password, shows counts only, and counts as a reveal for the browser reveal budget**, so it can't be used quietly to learn password lengths. Suggestion: yes; it keeps the preview quick for you and costly for someone who took over your session.
3. **Suggestions only in an item's own rules field for now**, not in the account rules form. Suggestion: yes; the account form already loads rules strings, and the item field is where site prose is the stuck moment.
4. **The success test:** 20 real rule texts, a match on 16 or more and faster than typing, with a test key you provide and a cost you approve when it's run. Suggestion: yes; if it fails, the AI plan stops before step 2.
5. **Build it in the three steps of §6.** Suggestion: yes.

## Consequences

- An owner with AI on can turn a site's prose into checked rules in one step; everyone else keeps today's path.
- The impact preview removes the blind save for account rules for everyone, with no AI.
- Keynest's AI input widens by one field of owner-pasted text, bounded and disclosed; every output a person sees is computed by Keynest.

## Threat model

- **T16** (AI feature leaks secrets or gains authority): the residual gains "pasted rule text reaches the owner's chosen provider". Controls: its own switch, disclosure, the browser's password and username refusal, the output schema and the two parsers, no model text shown, no authority, the log canary. Stays at its current rating.
- **T24** (the health check as an oracle and as load): the preview uses the same check, its one-at-a-time cap and its own rate limit, and counts as a reveal, so a hijacked browser session can't use draft rules to learn password lengths or pieces beyond the budget.
- **T07**: unchanged; no item name, address or username is sent.
- **T11**: the log canary covers the new text and output.

## References

- [ADR-0038](ADR-0038-ai-plan.md) step 1, [ADR-0010](ADR-0010-ephemeral-byok-policy-explanation.md), [ADR-0019](ADR-0019-ai-egress-boundaries.md), [ADR-0028](ADR-0028-vault-health-report.md), [ADR-0030](ADR-0030-policy-interoperability.md) §2, [ADR-0032](ADR-0032-browser-companion.md) §4.
- [Idea catalog](../../design/ideas/CATALOG.md): IDEA-002, IDEA-004, IDEA-R02, IDEA-R05.
- [Roadmap](../../contributing/project/roadmap.md) Phase 9 (two-parser rule, success test).
