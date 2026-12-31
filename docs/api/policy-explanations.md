# BYOK policy explanations

The Manager API and web workflow implement [ADR-0010](../architecture/decisions/ADR-0010-ephemeral-byok-policy-explanation.md). An owner's key is used for one request and not kept, unless they [saved it](saved-ai-keys.md). AI explanations are disabled by default. Existing vault, tools and readiness routes do not invoke a provider.

## Manager Web

Open **AI settings → AI setup** in Account settings, or follow **Explain the built-in policy with AI** from the password-policy tool to open that setup. The setup reads which providers the server offers. With two, you choose one, and a key typed before you switch is cleared. With none, it says AI isn't set up. Labels, the disclosure line and errors name the chosen provider, and choosing Google Gemini adds a note on its free-tier terms (see below). The key field is a text field drawn as dots, not a password field, because browsers offer to save what is typed in a password field and ignore `autocomplete="off"` there. It is marked `one-time-code`, so that Chrome doesn't take the key for a username. Its form is marked `autocomplete="off"`, because Chrome and Edge otherwise write what is typed in a text field to their session files on disk. The explanation request checks provider access and returns the result to **Why these rules?**, where the page scrolls and moves the focus to the answer once the rules above it have loaded. Rejected keys and provider failures return to the same form with different guidance. Closing setup clears any unsubmitted key and cancels the browser’s pending request.

## Contract

`POST /api/v1/ai/policy/explain` requires the existing Manager session bearer in `Authorization` (or, when [browser sessions](../operators/browser-sessions.md) are enabled, the CSRF-checked session cookie) and a per-invocation provider key in `X-Keynest-AI-Key`. Its only JSON fields are:

```json
{"providerId":"openai","policyId":"keynest.default.v1"}
```

In place of the key header, a browser session may send a third field, `"savedKey": true`, to use the owner's [saved key](saved-ai-keys.md#using-a-saved-key).

`providerId` is `openai` or `gemini`, and must be one the server offers (see `aiProviders` in the [account rules answer](account-password-policy.md#http-contract)); any other answers `400 AI_PROVIDER_UNSUPPORTED` without a call.

Unknown/duplicate fields, trailing JSON, non-text identifiers and bodies over 8192 bytes are rejected. Duplicate key headers and credentials outside 1–4096 printable non-space ASCII characters are rejected without echo. Only the built-in default policy is supported. There is no custom prompt, endpoint, model, user policy, vault lookup or mutation input.

The response contains `providerId`, `policyId` and `explanation`, with `Cache-Control: no-store`. The explanation is untrusted plain text, nonblank and at most 4000 Java UTF-16 characters. Manager Web renders the explanation through text binding and clears the key input on submission. Credentials remain request-scoped with best-effort mutable-buffer clearing; Java/HTTP/runtime String copies cannot be guaranteed erased.

The provider receives only 11 scalar policy facts: min/max length; upper/lower/digit/symbol requirements; minimum categories; ambiguity, whitespace and username-substring flags; and optional max age. Policy IDs, descriptions, denylists/regexes, accounts, metadata, passwords, envelopes and keys are absent from prompt data. The fixed instruction sent with the facts says that the max age is only a suggested time between changes, which Keynest uses for reminders, and to leave out the minimum categories when all four character types are required. A model can still ignore it; the rules Keynest applies are the ones in the checklist.

## Configuration and limits

- `KEYNEST_AI_ENABLED` defaults to false.
- `KEYNEST_AI_OPENAI_MODEL` has no default. The operator must review a model supporting Responses structured JSON output with a single assistant message.
- `KEYNEST_AI_GEMINI_MODEL` has no default ([ADR-0040](../architecture/decisions/ADR-0040-gemini-provider.md)). Set a pinned Gemini model code that supports structured JSON output, such as the code Google's models page lists without the `models/` prefix, never a `-latest` alias. Like the OpenAI model, it must be 1 to 128 letters, digits, `.`, `_` or `-`, starting with a letter or digit; anything else means Gemini isn't offered. A Flash or Flash-Lite model is recommended. Thinking counts against the 512 output tokens, so for the Gemini 2.5 and 3 models in Google's thinking guide Keynest sends the lowest thinking setting the family allows; other models get no setting and use their default. A model that still runs out answers `AI_INVALID_OUTPUT`.
- A provider is offered only when `KEYNEST_AI_ENABLED=true` and its model is set and valid. A provider with no model is refused with `400 AI_PROVIDER_UNSUPPORTED` before admission, with no network access, and doesn't prevent startup.
- The OpenAI adapter uses only `https://api.openai.com/v1/responses`. The Gemini adapter uses only `https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent`, with the key in `x-goog-api-key` and never in the address; the model name pattern allows no `/`, `:`, `%` or `?`, so it can't change the address. No endpoint/proxy override is exposed. The package-private test constructors permit only a loopback HTTP mock at the same path.
- Transport uses normal TLS, no redirects, an explicit direct proxy selector, HTTP/1.1, no application retries, a 3-second connection bound and 15-second total future/request bound. Timed-out/interrupted work is cancelled locally; cancellation cannot guarantee upstream billing stops.
- Responses are bounded to 32768 bytes while reading; non-identity content encoding is rejected. The OpenAI request sets `store:false`, non-streaming output, an empty tools list, 512 output tokens and strict single-field JSON output. Incomplete/refusal/tool/multiple-message/malformed/extra-field responses are rejected. The Gemini request sends a system instruction, one user part, `responseMimeType: application/json` with the same strict schema, 512 output tokens and one candidate, with no tools, cached content, files or earlier turns. Its answer is used only with one candidate, `finishReason` `STOP`, role `model` and one text part not marked as a thought; a blocked prompt, safety or length stop, a function call or extra fields are rejected. Google's error message text is never read: only `error.details[].reason == API_KEY_INVALID` (or HTTP 401/403) maps to `AI_PROVIDER_AUTH_FAILED`, and HTTP 429, a used-up quota for the key, maps to `AI_RATE_LIMITED`. Output parsing and reflection checks are still enforced locally.
- Admission has no queue: two active calls, five admitted requests per authenticated user/minute and twenty per process/minute, using fixed windows. Counters reset each minute and retain at most twenty distinct user IDs per window. Repeated lease close cannot increase concurrency. Replicas multiply these bounds; this is not a distributed limiter or monetary guarantee.

The local Compose file intentionally does not forward AI settings or provider keys. Enabling AI in a deployed container needs explicit operator configuration. No server-wide provider key is configured or read. The key is used only in the selected request's upstream authorization header, never prompt/telemetry/persistence; an owner's [saved key](saved-ai-keys.md) is the one exception to the last.

## Errors and events

All AI failures return a fixed `error` code with no-store caching. Existing session authentication retains its own 401 contract.

| HTTP | Codes |
| --- | --- |
| 400 | AI_INVALID_REQUEST, AI_PROVIDER_UNSUPPORTED, AI_POLICY_UNSUPPORTED, AI_CREDENTIAL_REQUIRED, AI_CREDENTIAL_INVALID |
| 413 | AI_REQUEST_TOO_LARGE |
| 429 | AI_RATE_LIMITED, AI_CAPACITY_LIMITED |
| 503 | AI_DISABLED |
| 504 | AI_TIMEOUT |
| 502 | AI_PROVIDER_AUTH_FAILED, AI_UNAVAILABLE, AI_INVALID_OUTPUT |

Each error's code is also the `AI_POLICY_EXPLAIN` security event's `result` ([security events](../security/events.md)), so an operator can tell a key the provider refused from a provider that was down.

Rules suggested from pasted text, a second AI use with its own switch and `AI_RULES_SUGGEST` event, are described in [policy help](policy-help.md#rules-suggestion). For the explanation, only fixed `AI_POLICY_EXPLAIN` HTTP events, with the outcome and a fixed result, are added under [ADR-0009](../architecture/decisions/ADR-0009-sanitized-http-security-events.md). No prompt, response text, key, provider request identifier or policy metadata is logged. Upstream exception/cause/body text is not returned. An exact credential echo is rejected in the raw response and decoded explanation; transformed encodings or a malicious provider are outside that narrow reflection check.

## Evidence and remaining gates

The fake-adapter tests exercise minimal projection, redacted/closed credentials, no-call rejection paths, quotas, concurrency, provider failures and output validation. Mock HTTP tests exercise serialization/credential separation, successive credentials, redirect/proxy denial, bounded reads, strict parsing, slow-body timeout, interruption and destination restrictions. Spring tests cover authentication, disabled/core behavior, duplicate/oversized inputs, stable errors and log redaction. No test contacts the real provider.

Manager Web CI uses mocked HTTP to verify the fixed request body and separate credential header, clearing the input, rendering provider output as text, suppressing raw provider errors and cancelling the request on navigation.

### Operator verification

1. With default settings, sign in to Manager and open **Account settings → AI settings → AI setup**. It should say that AI explanations aren't set up, with no key field. A direct `POST /api/v1/ai/policy/explain` with a dummy key should return `503 AI_DISABLED`. Existing vault and tools routes should remain usable.
2. For live verification, use an isolated deployment and explicitly approve the provider data disclosure and possible charges. Configure `KEYNEST_AI_ENABLED=true` and set `KEYNEST_AI_OPENAI_MODEL` or `KEYNEST_AI_GEMINI_MODEL` to the reviewed model. Use a dedicated test key entered directly in the page. For Gemini, limit the key in Google Cloud to the Generative Language API.
3. Submit once and verify a plain-text explanation and an empty key field. Record the environment, model and outcome without storing the key or copying raw request headers.
4. Restore `KEYNEST_AI_ENABLED=false` and verify the disabled behavior again (step 1). This rollback requires no schema, key or session migration.

Live-provider verification remains pending.

## Provider references checked for implementation

- [Responses creation API](https://developers.openai.com/api/reference/resources/responses/methods/create)
- [Structured outputs](https://developers.openai.com/api/docs/guides/structured-outputs?api-mode=responses)
- [Provider data controls](https://developers.openai.com/api/docs/guides/your-data)

`store:false` requests no Responses application-state storage; it is not a claim of universal zero retention. Provider abuse-monitoring/retention terms and account controls still apply. No provider account, plan access or model availability is assumed.

For Gemini, Keynest uses `generateContent`, which keeps no conversation for a later turn, and not the Interactions API, which stores interactions by default. Google's terms differ by tier: on the free (unpaid) tier Google may use prompts and answers to improve its products and people may review them, and the terms ask that no sensitive, confidential or personal information be sent; on the paid tier they aren't used to improve products and are logged for a limited time to detect abuse. In the European Economic Area, Switzerland and the UK the paid terms apply to every tier. The explanation sends only the 11 built-in policy facts, so it holds nothing personal.

- [Gemini structured outputs](https://ai.google.dev/gemini-api/docs/generate-content/structured-output)
- [Gemini thinking](https://ai.google.dev/gemini-api/docs/generate-content/thinking)
- [Gemini API terms](https://ai.google.dev/gemini-api/terms-archive/terms_10_07_25)
