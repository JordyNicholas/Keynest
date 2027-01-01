# BYOK policy explanations

The Manager API and web workflow implement [ADR-0010](../architecture/decisions/ADR-0010-ephemeral-byok-policy-explanation.md). An owner's key is used for one request and not kept, unless they [saved it](saved-ai-keys.md). AI explanations are disabled by default. Existing vault, tools and readiness routes do not invoke a provider.

## Manager Web

Open **AI settings → AI setup** in Account settings, or follow **Explain the built-in policy with AI** from the password-policy tool to open that setup. The setup reads which providers the server offers. With more than one, you choose, and none is chosen for you unless you saved a key for it. A key typed before you switch is cleared. With none, it says AI isn't set up. Labels, the disclosure line and errors name the chosen provider. Under the choice, the page says what that provider does with what you send, and whether Keynest has tried it with a real key ([below](#providers-and-their-data-notices)). The key field is a text field drawn as dots, not a password field, because browsers offer to save what is typed in a password field and ignore `autocomplete="off"` there. It is marked `one-time-code`, so that Chrome doesn't take the key for a username. Its form is marked `autocomplete="off"`, because Chrome and Edge otherwise write what is typed in a text field to their session files on disk. The explanation request checks provider access and returns the result to **Why these rules?**, where the page scrolls and moves the focus to the answer once the rules above it have loaded. Rejected keys and provider failures return to the same form with different guidance. Closing setup clears any unsubmitted key and cancels the browser’s pending request.

## Contract

`POST /api/v1/ai/policy/explain` requires the existing Manager session bearer in `Authorization` (or, when [browser sessions](../operators/browser-sessions.md) are enabled, the CSRF-checked session cookie) and a per-invocation provider key in `X-Keynest-AI-Key`. Its only JSON fields are:

```json
{"providerId":"openai","policyId":"keynest.default.v1"}
```

A provider with `needsKey: false` takes no key: a request with a key header or `savedKey: true` answers `400 AI_INVALID_REQUEST`.

In place of the key header, a browser session may send a third field, `"savedKey": true`, to use the owner's [saved key](saved-ai-keys.md#using-a-saved-key).

`providerId` is `openai`, `anthropic`, `gemini`, `mistral`, `groq`, `openrouter`, `kimi`, `deepseek`, `xai` (Grok), `together`, `fireworks`, `cerebras`, `zai` or the `custom-…` ID of a [server the operator added](../operators/ai-own-server.md), and must be one the server offers (see `aiProviders` in the [account rules answer](account-password-policy.md#http-contract)); any other answers `400 AI_PROVIDER_UNSUPPORTED` without a call.

Unknown/duplicate fields, trailing JSON, non-text identifiers and bodies over 8192 bytes are rejected. Duplicate key headers and credentials outside 1–4096 printable non-space ASCII characters are rejected without echo. Only the built-in default policy is supported. A request can't name a prompt, an address, a model or a user policy, and nothing reads the Vault or changes anything.

The response contains `providerId`, `policyId` and `explanation`, with `Cache-Control: no-store`. The explanation is untrusted plain text, nonblank and at most 4000 Java UTF-16 characters. Manager Web renders the explanation through text binding and clears the key input on submission. Credentials remain request-scoped with best-effort mutable-buffer clearing; Java/HTTP/runtime String copies cannot be guaranteed erased.

The provider receives only 11 scalar policy facts: min/max length; upper/lower/digit/symbol requirements; minimum categories; ambiguity, whitespace and username-substring flags; and optional max age. Policy IDs, descriptions, denylists/regexes, accounts, metadata, passwords, envelopes and keys are absent from prompt data. The fixed instruction sent with the facts says that the max age is only a suggested time between changes, which Keynest uses for reminders, and to leave out the minimum categories when all four character types are required. A model can still ignore it; the rules Keynest applies are the ones in the checklist.

## Configuration and limits

- `KEYNEST_AI_ENABLED` defaults to false.
- `KEYNEST_AI_PROVIDERS` lists the reviewed providers to offer, separated by commas. The full list is `openai,anthropic,gemini,mistral,groq,openrouter,kimi,deepseek,xai,together,fireworks,cerebras,zai` ([ADR-0042](../architecture/decisions/ADR-0042-any-ai-provider.md)). It is empty by default. There is no `all`, so read each provider's [data notice](#providers-and-their-data-notices) before you name it. A named provider uses its reviewed model unless its own setting below names another. A name Keynest doesn't know is ignored, with one warning in the log at startup that doesn't repeat it.
- `KEYNEST_AI_OPENAI_MODEL` replaces OpenAI's reviewed model, `gpt-6-luna`, and turns OpenAI on without `KEYNEST_AI_PROVIDERS`. Use a model that supports structured JSON output in the Responses API. Reasoning counts against the output tokens. Keynest turns it off for `gpt-6-luna` and `gpt-6-sol`, whose pages say it can be, and allows 512 output tokens. Any other model gets no reasoning setting and 2,048 output tokens.
- `KEYNEST_AI_GEMINI_MODEL` replaces Gemini's reviewed model, `gemini-3.5-flash-lite`, and turns Gemini on without `KEYNEST_AI_PROVIDERS` ([ADR-0040](../architecture/decisions/ADR-0040-gemini-provider.md)). Set a pinned Gemini model code that supports structured JSON output, such as the code Google's models page lists without the `models/` prefix, never a `-latest` alias. Like the OpenAI model, it must be 1 to 128 letters, digits, `.`, `_` or `-`, starting with a letter or digit; anything else means Gemini isn't offered. A Flash or Flash-Lite model is recommended. Thinking counts against the output tokens, so for the Gemini 2.5 and 3 models in Google's thinking guide Keynest sends the lowest thinking setting the family allows and allows 512 output tokens; other models get no setting, use their default and may use 2,048. A model that still runs out answers `AI_INVALID_OUTPUT`.
- `KEYNEST_AI_ANTHROPIC_MODEL` replaces Anthropic's reviewed model, `claude-haiku-5-5`. Unlike the two settings above, it doesn't turn its provider on: Anthropic is offered only when `KEYNEST_AI_PROVIDERS` names it. Use a model that supports structured outputs in the Messages API, with the same name rules as above. Thinking counts against the output tokens. Keynest turns it off for `claude-haiku-5-5` and `claude-opus-5`, which [Anthropic's page](https://platform.claude.com/docs/en/build-with-claude/thinking/turn-off) says take that setting, and allows 512 output tokens. Any other model gets no thinking setting and 2,048 output tokens, and one that still runs out answers `AI_INVALID_OUTPUT`.
- `KEYNEST_AI_MISTRAL_MODEL`, `KEYNEST_AI_GROQ_MODEL`, `KEYNEST_AI_OPENROUTER_MODEL`, `KEYNEST_AI_KIMI_MODEL`, `KEYNEST_AI_DEEPSEEK_MODEL`, `KEYNEST_AI_XAI_MODEL`, `KEYNEST_AI_TOGETHER_MODEL`, `KEYNEST_AI_FIREWORKS_MODEL`, `KEYNEST_AI_CEREBRAS_MODEL` and `KEYNEST_AI_ZAI_MODEL` replace the reviewed models in the [table below](#the-providers-that-share-an-adapter), and don't turn a provider on. For all of them but DeepSeek and Grok, the name may also hold `/` and `:`, because it goes only in the request's body. A model Keynest doesn't know gets no thinking setting and 2,048 output tokens.
- `KEYNEST_AI_CUSTOM_0_…` to `KEYNEST_AI_CUSTOM_4_…` add [servers of your own](../operators/ai-own-server.md), with their own limits: 60 seconds, one request at a time for all of them, and 2,048 output tokens.
- A reviewed provider is offered only when `KEYNEST_AI_ENABLED=true`, the operator named it (or, for OpenAI and Gemini, set its model), and that model name is valid. A wrong model name is never swapped for the reviewed one. A provider that isn't offered is refused with `400 AI_PROVIDER_UNSUPPORTED` before admission, with no network access, and doesn't prevent startup.
- The OpenAI adapter uses only `https://api.openai.com/v1/responses`. The Gemini adapter uses only `https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent`, with the key in `x-goog-api-key` and never in the address; the model name pattern allows no `/`, `:`, `%` or `?`, so it can't change the address. The Anthropic adapter uses only `https://api.anthropic.com/v1/messages`, with the key in `x-api-key` and `anthropic-version: 2026-10-21`. The others use the addresses in the table below, with the key in `Authorization`. No setting changes any of these addresses, and there is no proxy setting. The package-private test constructors permit only a loopback HTTP mock at the same path.
- Transport uses normal TLS, no redirects, an explicit direct proxy selector, HTTP/1.1, at most [one more attempt](policy-help.md#rules-suggestion) when the provider was unavailable, a 3-second connection bound and 15-second total future/request bound. Timed-out/interrupted work is cancelled locally; cancellation cannot guarantee upstream billing stops.
- Responses are bounded to 32768 bytes while reading; non-identity content encoding is rejected. The OpenAI request sets `store:false`, non-streaming output, an empty tools list, the output-token limit above and strict single-field JSON output. Its answer may hold reasoning items and working notes, which OpenAI marks `phase: commentary`; both are passed over unread. Exactly one other message must be there. Incomplete, refused, tool, several-answer, malformed and extra-field responses are rejected. The Gemini request sends a system instruction, one user part, `responseMimeType: application/json` with the same strict schema, the output-token limit above and one candidate, with no tools, cached content, files or earlier turns. Its answer is used only with one candidate, `finishReason` `STOP`, role `model` and one text part not marked as a thought; a blocked prompt, safety or length stop, a function call or extra fields are rejected. Google's error message text is never read: only `error.details[].reason == API_KEY_INVALID` (or HTTP 401/403) maps to `AI_PROVIDER_AUTH_FAILED`, and HTTP 429, a used-up quota or limit of the key, maps to `AI_RATE_LIMITED` for every provider. The Anthropic request sends the instruction in `system`, one user message, the same schema in `output_config.format`, the output-token limit above and non-streaming output, with no tools, cached prompt, files or earlier turns. Its answer is used only with `stop_reason` `end_turn`, role `assistant` and one text block as the last block; thinking blocks before it are passed over unread, and a refusal, a cut-off answer, one that missed the schema, a tool call or a second text block is rejected. HTTP 401 and 403 map to `AI_PROVIDER_AUTH_FAILED` and 429 to `AI_RATE_LIMITED`; nothing else in Anthropic's errors is read. Output parsing and reflection checks are still enforced locally.
- Admission has no queue: two active calls, five admitted requests per authenticated user/minute and twenty per process/minute, using fixed windows. Counters reset each minute and retain at most twenty distinct user IDs per window. Repeated lease close cannot increase concurrency. Replicas multiply these bounds; this is not a distributed limiter or monetary guarantee.

The local Compose file intentionally does not forward AI settings or provider keys. A [second file](../operators/ai-own-server.md#the-quick-way-ollama-beside-keynest) turns AI on with a model of your own. Enabling AI in a deployed container needs explicit operator configuration. No server-wide provider key is configured or read. The key is used only in the selected request's upstream authorization header, never prompt/telemetry/persistence; an owner's [saved key](saved-ai-keys.md) is the one exception to the last.

## The providers that share an adapter

Each is one reviewed entry in code. Its address, request fields and data notice change only with a review, never through a setting.

| Provider | Address | Reviewed model | Thinking | Other fields |
| --- | --- | --- | --- | --- |
| Mistral | `https://api.mistral.ai/v1/chat/completions` | `mistral-small-2603` | Off. 512 output tokens | None |
| Groq | `https://api.groq.com/openai/v1/chat/completions` | `openai/gpt-oss-20b` | Low, and left out of the answer. 2,048 output tokens | None |
| OpenRouter | `https://openrouter.ai/api/v1/chat/completions` | `openai/gpt-oss-20b` | Low, and left out of the answer. 2,048 output tokens | Asks for companies with zero data retention that don't collect the text and support every field sent |
| Kimi | `https://api.moonshot.ai/v1/chat/completions` | `kimi-k3.2-flash` | Low, the least it takes. 2,048 output tokens | None |
| DeepSeek | `https://api.deepseek.com/responses` | `deepseek-flash` | Off. 512 output tokens | None |
| Grok (`xai`) | `https://api.grok.com/v1/responses` | `grok-4.3` | Off. 512 output tokens | `store: false`, and "or null" written as `anyOf` |
| Together AI | `https://api.together.ai/v1/chat/completions` | `zai-org/GLM-5.2` | Off. 512 output tokens | The schema in the instructions as well |
| Fireworks AI | `https://api.fireworks.ai/inference/v1/chat/completions` | `accounts/fireworks/models/deepseek-v4p1-flash` | Low. 2,048 output tokens | The schema in the instructions as well, "or null" written as `anyOf`, and no `strict` |
| Cerebras | `https://api.cerebras.ai/v1/chat/completions` | `gpt-oss-120b` | Low, and left out of the answer. 2,048 output tokens | "Or null" written as `anyOf` |
| Z.ai | `https://api.z.ai/api/paas/v4/chat/completions` | `glm-5.3-flash` | Low, the least it takes. 2,048 output tokens | Asks for JSON, with the schema only in the instructions |

- **All but DeepSeek and Grok** copy the Chat Completions shape. The request holds the instruction, one user message and the schema, with no tools, streaming or earlier turns. The answer is used only with one choice, `finish_reason` `stop` (or `eos` from Together AI, whose page lists it for a finished answer), role `assistant`, text content, no tool call and no refusal. Reasoning in a field of its own is passed over unread.
- **DeepSeek** copies OpenAI's Responses shape, so it uses that adapter, without `store`, `strict` and the tools list, which its page doesn't document. Its page offers a schema but doesn't say that it is enforced. Keynest checks every answer's fields either way.
- **Grok** uses that adapter too, with `store: false` and `strict` but no tools list. The company changed its name from xAI to SpaceXSI, and its API's address from `api.x.ai` to `api.grok.com`. The ID stays `xai`, so that one wrong letter can't turn Grok into Groq, another company. Only `grok-4.3` can answer without thinking; any other model gets no thinking setting.
- **Z.ai and Fireworks AI** document less about holding to a schema: Z.ai takes none, and Fireworks AI doesn't document `strict`. A wrong form is refused, never repaired.
- **Z.ai's key** can't be checked before it is saved, because its pages document no address that only reads and needs the key. A wrong key shows at its first use.
- **Errors** map as for the others: 401 and 403 are a refused key, 429 a limit, and anything else is unavailable. Grok answers 400 for a wrong key. Keynest takes that as a refusal when it checks a key before saving it, but shows "unavailable" when you use one, because a 400 can then have other causes. So if Grok is unavailable every time, check the key. An account with no credit answers 402 at DeepSeek, OpenRouter and Together AI, shown as unavailable, and 429 at Kimi and Z.ai, shown as a limit. Fireworks AI answers 402 for an unpaid account and 412 for a suspended one, both shown as unavailable. Kimi and Z.ai also answer 429 when they are overloaded. OpenRouter also answers 403 when a rule in your account blocks a request.
- **OpenRouter** passes the text to whichever company runs the model. When none meets Keynest's conditions, the request fails instead of going to one that doesn't. Keynest refuses a model name that ends in `:online`, because OpenRouter then searches the web with the text. OpenRouter then isn't offered. Don't choose a model that searches the web by itself, either. Your OpenRouter account can also have plugins that apply to every request, such as web search. Keynest can't see those, so leave them off.
- **Not settled by the documentation:** Mistral's pages use two names for the schema's field, and Keynest sends the one in its worked example. If that is the wrong one, every request to Mistral fails with an error. Together AI's and Grok's pages don't say how to write "a number or null" in a schema. Keynest sends Together AI a list of types and Grok `anyOf`, which its page lists.
- **Mistral's `mistral-large-4-0`** always thinks and then answers in a form Keynest doesn't read. Use `mistral-small-2603` or `mistral-medium-3-5`.

## Providers and their data notices

Manager Web shows these notes under the provider choice, before anything is sent. They live in code beside each provider's address, so neither changes without review. They are Keynest's words for what the provider's own pages said on December 31, 2026 (January 1, 2027, for the last five), and the maintainer reads those pages again with each release that changes the list.

| Provider | Trains on it | Keeps it | Where |
| --- | --- | --- | --- |
| OpenAI | [No, unless the key's account opted in](https://developers.openai.com/api/docs/guides/your-data) | Up to 30 days to check for misuse, or longer where the law or a risk of harm calls for it | Depends on [the region set for the key's project](https://developers.openai.com/api/docs/guides/data-residency). Its pages name no default |
| Anthropic Claude | [No: its commercial terms say that it may not train its models on it](https://www.anthropic.com/legal/commercial-terms) | [Up to 30 days](https://privacy.claude.com/en/articles/7996866-how-long-do-you-store-commercial-api-data), or longer where the law calls for it. Text flagged as misuse is kept for up to 2 years | [Stored in the United States. The model may run in any region](https://platform.claude.com/docs/en/manage-claude/data-residency), unless the key's workspace is limited to the US |
| Google Gemini | [Free tier: Google may use it to improve its products, and people may review it. Paid tier: no](https://ai.google.dev/gemini-api/terms) | [55 days](https://ai.google.dev/gemini-api/docs/usage-policies) to check for misuse. The free tier's terms set no limit for other uses | Any country where Google or its agents have facilities |
| Mistral | [It may, on the free plan and on paid ones, unless you opt out](https://help.mistral.ai/en/articles/347617-do-you-use-my-user-data-to-train-your-artificial-intelligence-models) in the account's settings | [30 days to check for misuse](https://legal.mistral.ai/terms/privacy-policy/) | [The European Union](https://help.mistral.ai/en/articles/347629-where-do-you-store-my-data-or-my-organization-s-data), though some features may pass data on to other places |
| Groq | [Its agreement doesn't let it, unless you allow it](https://console.groq.com/docs/legal/services-agreement) | [Not kept](https://console.groq.com/docs/your-data), except for up to 30 days where Groq looks into a failure or misuse | What it keeps is stored in the United States |
| OpenRouter | [OpenRouter doesn't](https://openrouter.ai/privacy), [unless your account opted in](https://www.openrouter.ai/docs/guides/privacy/data-collection). Keynest asks for a company that [doesn't collect it](https://openrouter.ai/docs/guides/routing/provider-selection.md) | [Not kept as a routine](https://openrouter.ai/docs/guides/features/zdr), unless your account has logging on. OpenRouter or the company that runs the model may keep some to look into misuse, or where the law calls for it | OpenRouter's servers are in the United States. The company that runs the model may be anywhere |
| Kimi (Moonshot AI) | [Its terms let it use what you send to improve its services](https://platform.kimi.ai/docs/agreement/modeluse), which can include training, unless a written agreement says otherwise. Another of its pages says that [data of enterprise customers isn't used to train](https://platform.kimi.ai/docs/guide/zero-data-retention) | No fixed time given | Not said. Its terms follow the law of Singapore |
| DeepSeek | [Its privacy policy lets it, unless you write to opt out](https://cdn.deepseek.com/policies/en-US/deepseek-privacy-policy.html) | For as long as the account exists, and longer in some cases | China |
| Grok (SpaceXSI, formerly xAI) | [No, unless the account allowed it](https://spacexsi.com/legal/terms-of-service-enterprise) | [30 days, for auditing](https://docs.grok.com/developers/faq/security), or [longer where the law or a suspected misuse calls for it](https://spacexsi.com/legal/terms-of-service-enterprise) | Its pages promise no region for the address Keynest uses |
| Together AI | [No, nor to improve its products, unless the key's organization allowed it](https://docs.together.ai/docs/administration/privacy) | [Not kept](https://docs.together.ai/docs/zero-data-retention), unless the organization turned on prompt storage. Data computed from it may stay in memory or on disk for up to 24 hours | Its pages name no fixed place for the address Keynest uses |
| Fireworks AI | [No, unless the account allowed it](https://fireworks.ai/privacy-policy) | [Not kept for open models](https://docs.fireworks.ai/guides/security_compliance/data_handling), unless the account allowed it. A cache that serves only the key's account is [deleted within 24 hours](https://fireworks.ai/security) | [The United States, Germany, Iceland, Japan, Malaysia, Singapore or the United Kingdom](https://fireworks.ai/security) |
| Cerebras | [No, its terms don't let it](https://www.cerebras.ai/terms-of-service) | [Not kept](https://www.cerebras.ai/privacy-policy), apart from [a cache in memory](https://inference-docs.cerebras.ai/capabilities/prompt-caching) for up to an hour that serves only the key's organization | The United States and other countries |
| Z.ai (Jingsheng Hengxing Technology) | [Its terms](https://docs.z.ai/legal-agreement/terms-of-use) let it use the text to run and improve its services, but not to train models, except where needed to prevent abuse, for safety or to act on feedback | [Only as long as needed](https://docs.z.ai/legal-agreement/privacy-policy) to provide the service, prevent misuse or follow the law. No fixed time given | Generally Singapore |

**Tried or not.** A provider and model count as tried once a full [success test](../design/ai/policy-help-success-test.md) with a real key passed. Today that is only Google Gemini with `gemini-3.5-flash-lite`. Any other pair shows "Not tried yet" with the model's name. **No other provider has ever answered Keynest with a real key:** their adapters are checked only against mock servers built from each company's documentation. If one fails for you, the page shows an error; it can't change your Vault or your rules.

**A server the operator added** has no such note, because Keynest can't know. The page says: "Your Keynest operator set up this server, on a private network. Keynest can't see what it does with your text, or whether it passes it on." For a public one it says "on the public internet".

## If Anthropic doesn't answer

Anthropic's [errors page](https://platform.claude.com/docs/en/api/errors) says what each status means. Manager Web shows only Keynest's fixed messages, so check these in the Claude Console:

- **"Did not accept this key":** the key is wrong, expired or revoked, or isn't allowed to do this.
- **A limit that doesn't go away:** the account may have reached its monthly spend limit, which answers like a short-term limit until it ends.
- **Unavailable every time:** the model's name may be wrong or retired, or the key may have no access to it. The account may also have no credit, may have reached a spend limit you set yourself, or the key may belong to the whole organization. Keynest names no workspace, so use a key that belongs to one.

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
2. For live verification, use an isolated deployment and explicitly approve the provider data disclosure and possible charges. Configure `KEYNEST_AI_ENABLED=true` and name the provider in `KEYNEST_AI_PROVIDERS`. Use a dedicated test key entered directly in the page. For Gemini, limit the key in Google Cloud to the Generative Language API.
3. Submit once and verify a plain-text explanation and an empty key field. Record the environment, model and outcome without storing the key or copying raw request headers.
4. Restore `KEYNEST_AI_ENABLED=false` and verify the disabled behavior again (step 1). This rollback requires no schema, key or session migration.

Gemini has answered with a real key (December 31, 2026). No other provider has yet.

## Provider references checked for implementation

- [Responses creation API](https://developers.openai.com/api/reference/resources/responses/methods/create)
- [Structured outputs](https://developers.openai.com/api/docs/guides/structured-outputs?api-mode=responses)
- [Provider data controls](https://developers.openai.com/api/docs/guides/your-data)

`store:false` requests no Responses application-state storage; it is not a claim of universal zero retention. Provider abuse-monitoring/retention terms and account controls still apply. No provider account, plan access or model availability is assumed.

For Gemini, Keynest uses `generateContent`, which keeps no conversation for a later turn, and not the Interactions API, which stores interactions by default. Google's terms differ by tier: on the free (unpaid) tier Google may use prompts and answers to improve its products and people may review them, and the terms ask that no sensitive, confidential or personal information be sent; on the paid tier they aren't used to improve products and are logged for a limited time to detect abuse. In the European Economic Area, Switzerland and the UK the paid terms apply to every tier. The explanation sends only the 11 built-in policy facts, so it holds nothing personal.

For Anthropic, read on December 31, 2026:

- [API versions](https://platform.claude.com/docs/en/api/versioning) and [headers](https://platform.claude.com/docs/en/api/overview), which call `x-api-key` the older of two ways to send a key; both are accepted
- [Structured outputs](https://platform.claude.com/docs/en/build-with-claude/structured-outputs), their [schema rules](https://platform.claude.com/docs/en/build-with-claude/structured-outputs/schema-rules) and the [limits for models up to 5.5](https://platform.claude.com/docs/en/build-with-claude/structured-outputs/earlier-models). Anthropic caches the schema, which is Keynest's own and holds nothing of the owner's, for up to 24 hours since its last use
- [Stop reasons](https://platform.claude.com/docs/en/build-with-claude/handling-stop-reasons), [errors](https://platform.claude.com/docs/en/api/errors) and [turning thinking off](https://platform.claude.com/docs/en/build-with-claude/thinking/turn-off)

For the five that share an adapter, read on December 31, 2026:

- Kimi: [chat](https://platform.kimi.ai/docs/api/chat), [errors](https://platform.kimi.ai/docs/api/errors) and [models](https://platform.kimi.ai/docs/api/list-models)
- DeepSeek: [Responses](https://api-docs.deepseek.com/api/create-response.md), [errors](https://api-docs.deepseek.com/quick_start/error_codes/) and [models](https://api-docs.deepseek.com/api/list-models/)
- Mistral: [chat](https://docs.mistral.ai/api/endpoint/chat), [structured output](https://docs.mistral.ai/inference/conversations/structured-output/custom.md), [reasoning](https://docs.mistral.ai/inference/conversations/reasoning) and [models](https://docs.mistral.ai/api/endpoint/models)
- Groq: [API reference](https://console.groq.com/docs/api-reference), [structured outputs](https://console.groq.com/docs/structured-outputs.md), [reasoning](https://console.groq.com/docs/reasoning) and [errors](https://console.groq.com/docs/errors)
- OpenRouter: [chat](https://openrouter.ai/docs/api/api-reference/chat/send-chat-completion-request), [structured outputs](https://openrouter.ai/docs/guides/features/structured-outputs.md), [choosing companies](https://openrouter.ai/docs/guides/routing/provider-selection.md), [reasoning](https://openrouter.ai/docs/guides/best-practices/reasoning-tokens) and [the key address](https://openrouter.ai/docs/api/api-reference/api-keys/get-current-api-key.md)

For the next five, read on January 1, 2027:

- Grok: [Responses](https://docs.grok.com/developers/rest-api-reference/inference/responses), [structured outputs](https://docs.grok.com/developers/model-capabilities/text/structured-outputs.md), [reasoning](https://docs.grok.com/developers/model-capabilities/text/reasoning.md) and [errors](https://docs.grok.com/developers/debugging)
- Together AI: [chat](https://docs.together.ai/reference/chat-completions), [structured outputs](https://docs.together.ai/docs/inference/chat/structured-outputs.md), [reasoning](https://docs.together.ai/docs/inference/chat/reasoning.md) and [models](https://docs.together.ai/docs/serverless-models)
- Fireworks AI: [chat](https://docs.fireworks.ai/api-reference/post-chatcompletions) and [structured outputs](https://docs.fireworks.ai/structured-responses/structured-response-formatting.md)
- Cerebras: [chat](https://inference-docs.cerebras.ai/api-reference/chat-completions) and [structured outputs](https://inference-docs.cerebras.ai/capabilities/structured-outputs.md)
- Z.ai: [chat](https://docs.z.ai/api-reference/llm/chat-completion), [structured output](https://docs.z.ai/guides/capabilities/struct-output.md) and [errors](https://docs.z.ai/api-reference/api-code)

For Gemini:

- [Gemini structured outputs](https://ai.google.dev/gemini-api/docs/generate-content/structured-output)
- [Gemini thinking](https://ai.google.dev/gemini-api/docs/generate-content/thinking)
- [Gemini API terms](https://ai.google.dev/gemini-api/terms)
