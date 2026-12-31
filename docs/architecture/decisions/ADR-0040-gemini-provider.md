# ADR 0040 — Google Gemini as a second AI provider

## Status

**Accepted and built; success test passed narrowly with Gemini on December 31, 2026 (run 3, 16 of 20, accuracy only)** — December 23, 2026 (America/Sao_Paulo), #598, built in #599 (API and Manager Web, merged on the owner's yes) and the guides ([explanation](../../api/policy-explanations.md), [policy help](../../api/policy-help.md)), owner decision D39 ([roadmap §7](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions)). Proposed the same day. The owner asked for it on December 23: he has no OpenAI key, only a Google API key, and wants to run the [policy help success test](../../design/ai/policy-help-success-test.md) ([ADR-0039](ADR-0039-policy-help.md) §4) with it. It changes where AI data can go, so its code step needs his yes before it merges. It amends [ADR-0010](ADR-0010-ephemeral-byok-policy-explanation.md) and [ADR-0019](ADR-0019-ai-egress-boundaries.md) for one more fixed destination, and changes nothing else in them.

**Owner decision, December 23, 2026 (D39).** Asked whether to accept this ADR with the maintainer's suggestions, the owner answered: "Accept ADR-0040". So:
1. Google Gemini is accepted as a second provider at one fixed address, with his key per request and the same limits and checks as OpenAI.
2. It stays off until the operator sets a Gemini model.
3. Manager Web shows the free-tier note whenever Gemini is chosen.
4. Thinking is turned down to the least the model allows, and a Flash or Flash-Lite model is recommended.
5. A pass with Gemini counts for ADR-0039's gate, with the provider and model recorded.
6. It is built as one code step plus guides.

On question 5 he answered the same day that his key's project is on the free tier ("Free tier"), so the success test run costs nothing and falls under Google's free-tier terms. The suggestion of a dedicated key limited to the Generative Language API stands.

**Amended by [ADR-0041](ADR-0041-saved-ai-keys.md) (owner decision D41, December 28, 2026).** Gemini gains one more fixed address, `GET …/v1beta/models/{model}`, to check a key while it is saved, and a saved key may stand in for the one given per request.

**Amended by [ADR-0042](ADR-0042-any-ai-provider.md) (owner decision D42, December 31, 2026), step 1.** Gemini is also on when the operator names it in `KEYNEST_AI_PROVIDERS`, with `gemini-3.5-flash-lite` unless `KEYNEST_AI_GEMINI_MODEL` names another. A model outside its thinking table may use 2,048 output tokens. The free-tier note becomes a data notice, which every provider has. With two providers offered and no saved key, none is chosen in advance.

## Context

Both AI features call one port, `AiProvider`, today with one adapter: OpenAI's Responses API at one fixed address. The features are the policy explanation (ADR-0010) and rules suggested from a site's pasted text (ADR-0039). The request names the provider with `providerId`, and Manager Web always sends `openai`.

ADR-0019 already allows more than one provider. Each provider is a fixed destination reviewed in code, with the owner's own key sent per request and never stored. Arbitrary endpoints, proxies and a server-wide key stay out.

Google's Gemini API offers both of the things the adapter relies on:
- **Strict JSON output:** a JSON Schema, including `["string","null"]` types and `additionalProperties: false`.
- **A per-request key:** sent in the `x-goog-api-key` header.

With its `generateContent` method, no conversation is kept for a later turn. Google's newer Interactions API, by contrast, stores each interaction by default, for 1 day on the free tier and 55 days on the paid tier, unless `store` is `false`. The build step confirms these periods and the tier terms below against Google's pages.

Google's data terms differ by tier:
- **Unpaid (free) tier:** Google may use prompts and answers to improve its products, people may review them, and the terms say not to send sensitive, confidential or personal information.
- **Paid tier:** prompts and answers aren't used to improve products, and are logged for a limited time to detect abuse.
- **The European Economic Area, Switzerland and the UK:** the paid terms apply to every tier.

## Decision

### 1. A Gemini adapter behind the same port

A new `GeminiProvider` implements `AiProvider` with the id `gemini` and the display name **Google Gemini**. It sends `POST https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent`, a fixed address in code with only the operator's reviewed model name in it. The request carries:

- `systemInstruction`: the same fixed instruction the OpenAI adapter sends for each feature;
- `contents`: one user part holding exactly what the OpenAI adapter sends:
  - for the explanation, the 11 policy facts as JSON;
  - for the suggestion, the pasted text inside the `KEYNEST_DATA` block;
- `generationConfig`:
  - `responseMimeType: "application/json"`;
  - `responseJsonSchema`: the same strict schema, `{"explanation": string}` or `{"rules": string or null}`;
  - `maxOutputTokens: 512`;
  - `candidateCount: 1`;
  - `thinkingConfig` with the least thinking the model allows. Current Gemini models think by default, and that thinking counts against the 512 output tokens, so a thinking answer could stop with no text. For Gemini 3 models, that is `thinkingLevel` at its lowest value. For Gemini 2.5 models, it is `thinkingBudget: 0`. The adapter picks the setting from the model name's family, and the guide recommends a Flash or Flash-Lite model, whose thinking can be turned down;
- no tools, no `cachedContent`, no grounding, no files and no earlier turns.

The key goes only in `x-goog-api-key`, never in the address. The model name must match the existing pattern, which allows no `/`, `:` or `%`, so it can't change the address. The OpenAI adapter's transport rules apply unchanged:
- TLS, HTTP/1.1 and no redirects, ignoring any proxy settings;
- a 3-second connection limit and a 15-second total limit, with no retries;
- a 32 KiB answer limit and no compressed answers;
- the same check that the key doesn't come back in the answer.

The answer is used only when all of these hold:
- one candidate, with `finishReason` `STOP` and `role` `model`;
- one part, a text part, not marked `thought`. A `thoughtSignature` on that part is allowed. Any other part, a function call included, is refused;
- the text parses as exactly the schema's one field;
- the field passes the same checks as today. For the explanation, that is non-blank text of at most 4,000 characters. For the suggestion, it is null or a string of at most 1 KiB that then goes through ADR-0039's two parsers.

Fields around the answer, such as `usageMetadata`, `modelVersion` and `responseId`, are ignored and never logged. Everything else is refused as `AI_INVALID_OUTPUT`. That covers a blocked prompt, a safety stop, a `MAX_TOKENS` stop, more than one part, a thought part, a function call and extra fields in the answer object.

Errors map as follows, and no provider text is passed on:
- **`AI_PROVIDER_AUTH_FAILED`:** HTTP 401 or 403, or HTTP 400 when the error body, read with the same 32 KiB limit, has an `error.details[].reason` of exactly `API_KEY_INVALID`. The error's message text is never read.
- **`AI_RATE_LIMITED`:** HTTP 429, which a free-tier key reaches quickly. The guide says it means Google's quota for the key is used up.
- **`AI_UNAVAILABLE`:** anything else.

`v1beta` can change. If Google stops accepting a request field, the answer is an HTTP 400, so `AI_UNAVAILABLE`. An answer shape the adapter doesn't know is refused. Either way a change fails closed. The guide tells operators to set a pinned model name, never a `-latest` alias.

### 2. Configuration and which providers are offered

- **`KEYNEST_AI_GEMINI_MODEL`** (`keynest.ai.gemini-model`, next to `keynest.ai.openai-model`) has no default, like `KEYNEST_AI_OPENAI_MODEL`. The operator chooses a reviewed model that supports structured JSON output. The name must match the same pattern as the OpenAI model, which also keeps it safe in the address.
- **A provider is offered** only when `KEYNEST_AI_ENABLED=true` and its model is set. `AiProvider` gains a `configured()` check, and both features check it before admission. With no Gemini model set, nothing changes on upgrade: no new destination, and `providerId: "gemini"` answers `400 AI_PROVIDER_UNSUPPORTED` without a call. The same now holds for OpenAI with no model set. Today such a call is admitted and then fails with `AI_UNAVAILABLE`; it will answer `AI_PROVIDER_UNSUPPORTED` without being admitted.
- **The suggestion's own switch** (`KEYNEST_AI_RULES_SUGGEST_ENABLED`) still governs the suggestion for every provider.
- **What Manager Web is told:** `GET` and `PUT /api/v1/account/password-policy` add `aiProviders`, the providers offered, for example `[{"id":"openai","name":"OpenAI"},{"id":"gemini","name":"Google Gemini"}]`. It is left out when AI is off. `aiRulesSuggest` keeps its meaning, but it is true only when at least one provider is offered, so Manager Web never shows the area with no provider to choose.
- **Shared limits:** admission is shared across providers, so the explanation's limits stay the total, whichever provider is used.

### 3. Manager Web

- **Choosing a provider.** The suggestion area and the explanation setup read `aiProviders`. They show a provider choice when more than one is offered, and name the one provider otherwise. Every text that names OpenAI today names the chosen provider instead:
  - the key field's label and its format message;
  - the disclosure line ("Only the text above goes to Google Gemini, with your key…");
  - "Asking OpenAI…" and "Explain with OpenAI";
  - the error messages for a refused key and a slow answer;
  - the account page's "OpenAI setup", which becomes "AI setup".
- **A free-tier note for Gemini.** Under the disclosure line: "On Gemini's free tier, Google may use what you send to improve its products and people may review it, so paste only the site's public rules." That is the only text that leaves for the suggestion, and the page already refuses text that holds the form's password or username.

### 4. The success test

The [success test page](../../design/ai/policy-help-success-test.md) allows either provider. The run records which provider and model it used, and its results are recorded per provider. The 20 texts are public site rules, so the free tier is acceptable for them. The same bar applies: 16 of 20 and faster than typing.

### 5. Tests and evidence

- **Mock-server adapter tests**, the same as the OpenAI adapter's:
  - the exact request body and header;
  - the key only in the header;
  - no redirects and no inherited proxy;
  - bounded and slow answers, and no compressed answers;
  - a blocked prompt, `SAFETY`, `MAX_TOKENS`, two candidates, two parts, a function call, an extra field and the key echoed back;
  - the invalid-key and auth answers;
  - successive keys never mixing.
- **Integration tests:** `providerId: "gemini"` with no model set gives `400` and no call. With a fake Gemini adapter, the suggestion and the explanation work end to end. `aiProviders` lists only configured providers.
- **The T11 log canary** sends the key and the pasted text through the Gemini path.
- **ADR-0019's evidence table** gains a Gemini column. Live verification is the owner's success test run.

### 6. Build order

1. **API and Manager Web** (security update, needs the owner's yes before merge): the adapter, the setting, `aiProviders`, the provider choice, the disclosure and free-tier line, and the tests above.
2. **Guides** (documentation): the policy help and explanation pages, the README setting, the ADR-0010 and ADR-0019 notes, threat-model T16, and the success test page.

## Questions for the owner, with the maintainer's suggestions

1. **Accept Google Gemini as a second provider**, at one fixed Gemini address, with your key per request and the same limits and checks as OpenAI. Suggestion: yes. It lets you run the success test with the key you have, and adds no stored key or open endpoint.
2. **Off until the operator sets a Gemini model**, so an upgrade sends nothing new anywhere. Suggestion: yes.
3. **A free-tier note on the page** whenever Gemini is chosen. Suggestion: yes. Google's free-tier terms let it use and review what you send.
4. **Thinking turned down to the least the model allows, and a Flash or Flash-Lite model recommended**, so the 512-token answer limit from ADR-0010 stays as it is. Suggestion: yes. If a model still runs out, the page says so, and a lighter model is the fix, not a higher limit.
5. **Your key for the test.** Suggestion: a dedicated key, as ADR-0019 asks for live tests, limited in Google Cloud to the Generative Language API. Tell me whether its project is billed. If it isn't, the run is free but falls under the free-tier terms above. If it is, the run has a small cost for you to approve.
6. **The success test's gate.** Suggestion: a pass with Gemini counts for ADR-0039's gate, as long as the results page names the provider and model. A later OpenAI run would be recorded separately.
7. **Build it as one code step plus guides**, as §6 describes. Suggestion: yes.

## Consequences

- Owners with a Google key can use both AI features. People without one see no change.
- Keynest's AI traffic can now go to two reviewed destinations. Each is chosen per request, with the owner's own key, and the same output checks keep model text from reaching the page.
- Google's free tier is a weaker data deal than OpenAI's `store:false` or Google's paid tier. The page says so, and only public rule text or the 11 policy facts are ever sent.

## Threat model

- **T16** (AI feature leaks secrets or gains authority): the residual gains "on Gemini's free tier, what is sent may be used and reviewed by Google". The controls are the same as for OpenAI, plus the free-tier note. The rating stays as it is.
- **T11**: the canary covers the Gemini path.
- **T07**: unchanged, because no item name, address or username is sent.

## References

- [ADR-0010](ADR-0010-ephemeral-byok-policy-explanation.md), [ADR-0019](ADR-0019-ai-egress-boundaries.md), [ADR-0038](ADR-0038-ai-plan.md), [ADR-0039](ADR-0039-policy-help.md).
- Google: [structured outputs](https://ai.google.dev/gemini-api/docs/generate-content/structured-output), [models](https://ai.google.dev/gemini-api/docs/models), [Interactions API storage](https://ai.google.dev/gemini-api/docs/interactions.md.txt), [zero data retention](https://ai.google.dev/gemini-api/docs/zdr?hl=en), [Gemini API additional terms (October 2025)](https://ai.google.dev/gemini-api/terms-archive/terms_10_07_25). The exact request fields are checked against Google's reference when the adapter is built, because Google's documentation is moving to the Interactions API.
