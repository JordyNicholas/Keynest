# ADR 0019 — AI egress and credential boundaries

## Status

Accepted as a design contract through maintainer approval of reviewed PR #327 on November 27, 2026, merged at `d118e31ddd42d73dac141baadfcf9d8e0838f3e8`; #325. Implementation and enablement remain separately reviewed work. This acceptance does not authorize provider traffic, an agent runtime, a cookie migration or an M1 exit. ADR-0010 and ADR-0007 continue to govern the existing implementation.

**Amended by [ADR-0039](ADR-0039-policy-help.md) (owner decision D38, December 22, 2026).** The scalar-projection rule gains one free-text field: the rule text an owner pastes for the rules suggestion. Its evidence for the table below:

| Scenario | Evidence |
| --- | --- |
| Disabled (either switch off), anonymous, invalid body or key, over budget | `AiRulesSuggestionDisabledIntegrationTest`, `AiDisabledIntegrationTest`, `AiRulesSuggestionIntegrationTest`, and `AiCoreTest` for the admission it shares with the explanation: `503 AI_DISABLED`, `401`, `400` or `429` with zero provider calls |
| Input | Only the pasted text, inside a delimited data block (`OpenAiProviderTest`); text with control characters, line separators or the data-block marker never reaches the provider (`AiRulesSuggestionIntegrationTest`); Manager Web refuses text that contains a password or username of 4 characters or more typed in the form (`rules-suggestion.spec.ts`, `item-rules-editor.component.spec.ts`) |
| Output | Strict `{"rules": string or null}`; a second field, a non-string, more than 1 KiB, blank or the key is refused (`OpenAiProviderTest`); only a string both parsers accept and the writer gives back the same is answered, in Keynest's own form (`AiRulesSuggestionIntegrationTest`, including prompt-injection answers) |
| Logs | The T11 canary covers the pasted text, the suggested rules and the key at TRACE (`SecretCanaryLoggingHttpContract`) |
| Live provider | Done: the owner ran the [success test](../../design/ai/policy-help-success-test.md) with his Gemini key, free tier, at no cost; run 3 passed on accuracy on December 31, 2026 |

**Amended by [ADR-0040](ADR-0040-gemini-provider.md) (owner decision D39, December 23, 2026).** Google Gemini is a second fixed destination, chosen per request with the owner's own key. Its evidence:

| Scenario | Evidence |
| --- | --- |
| Off until set up | A provider with no or an invalid model isn't offered and is refused before admission with zero calls (`GeminiProviderTest`, `AiExplanationIntegrationTest`, `AiRulesSuggestionIntegrationTest`); `aiProviders` lists only configured providers (`AiRulesSuggestionIntegrationTest`, `AiDisabledIntegrationTest`) |
| Destination and key | One fixed address with only the checked model name in it; the key only in `x-goog-api-key`, never in the address or body; successive and concurrent keys never mix; the test seam allows only loopback at the same path (`GeminiProviderTest`) |
| Transport | The shared `AiTransport`: no redirects, no inherited proxy, 32 KiB, no compressed answers, slow-body timeout, at most one more attempt when the provider said it didn't handle the request or couldn't be reached (ADR-0039 §7) (`GeminiProviderTest`, `OpenAiProviderTest`) |
| Output | One candidate, `STOP`, role `model`, one text part not marked as a thought, with the schema's one field; a blocked prompt, safety, length or recitation stop, two candidates or parts, a function call, extra fields or the echoed key are refused (`GeminiProviderTest`) |
| Errors | Only Google's machine-readable reason is read; 401, 403 and `API_KEY_INVALID` give `AI_PROVIDER_AUTH_FAILED`, 429 gives `AI_RATE_LIMITED`, anything else `AI_UNAVAILABLE` (`GeminiProviderTest`) |
| End to end and logs | The explanation runs through the real Gemini adapter against a loopback Gemini (`AiExplanationIntegrationTest`); the T11 canary sends a suggestion and a refused answer echoing the key and text through it (`SecretCanaryLoggingHttpContract`) |
| Manager Web | The chosen provider is named everywhere, a key is cleared on switching, and the free-tier note shows for Gemini (`item-rules-editor.component.spec.ts`, `policy-explanation.component.spec.ts`) |
| Live provider | Done: run 3 of the success test, with his Gemini key, December 31, 2026 |

**Amended by [ADR-0039 §7](ADR-0039-policy-help.md#7-the-second-try-d40-december-28-2026) (owner decision D40, December 28, 2026).** The no-retry rule gains one bounded exception, and the suggestion's output changes shape. Its evidence:

| Scenario | Evidence |
| --- | --- |
| Retry | One more attempt after 502 or 503 and after a refused connection, recorded as two attempts; never after 400, 401, 429, 500 or 504; both attempts inside one total limit, so a slow first attempt leaves no second (`GeminiProviderTest`, `OpenAiProviderTest`) |
| Output | Strict fixed fields, every one required and no others; a wrong type, value or field, a list over 200 characters, or the key is refused (`GeminiProviderTest`, `OpenAiProviderTest`); contradictory fields give `UNREADABLE`, and a key in a list never reaches the rules (`AiRulesSuggestionIntegrationTest`); every expected answer of the success test and of the 26 development texts can be reached through the fields (`PolicyHelpSuccessTextsTest`) |
| Events | `provider_status` and `attempts` only for the two AI actions, only in their fixed ranges (`SecurityEventTest`) |
| Live provider | Done: run 3 of the [success test](../../design/ai/policy-help-success-test.md) matched 16 of 20 on December 31, 2026 |

**Amended by [ADR-0041](ADR-0041-saved-ai-keys.md) (owner decision D41, December 28, 2026).** The saved key is the one persistent credential: it serves later requests of its own owner to its own provider only. The owner's data key, or the environment vault key with the keyring off, may also seal it, inside the same process, and is still never sent to a provider. Its evidence for the table below:

| Scenario | Evidence |
| --- | --- |
| Custody and isolation | `SavedAiKeysTest`, `SavedAiKeyHttpContract` (H2 and PostgreSQL) and `KeyringSavedAiKeyContract`: no key in the clear in any column or answer; an envelope moved to another owner, provider or save refuses to open; another owner or session never reaches it |
| Zero provider calls | `SavedAiKeysTest` for the switch; `SavedAiKeyHttpContract` for a bearer session, two-step off, no or used-up confirmation, both or neither key source, and saving without a fresh password |
| The check | `AiKeyCheckTest`: exact address, headers and empty body, no redirects or proxy, each answer in ADR-0041 §4 |
| Logs | `SavedAiKeyLoggingTest` and `AiKeyConfirmationsTraceTest` at TRACE |
| Browser | `verify-browser-session.mjs` (Chrome and Firefox, including the profile on disk) and `verify-safari-session.mjs` |

**Amended by [ADR-0042](ADR-0042-any-ai-provider.md) (owner decision D42, December 31, 2026), step 1.** No new destination. Its evidence:

| Scenario | Evidence |
| --- | --- |
| Off until named | Nothing is offered until the operator names a provider or sets its model; an unknown name is ignored, and a wrong model is never swapped (`AiCatalogTest`) |
| What the page says | Every reviewed provider has a complete data notice and only the tried pair says so (`AiCatalogTest`); no provider is chosen in advance, and the notice and label show for the chosen one (`policy-explanation.component.spec.ts`, `item-rules-editor.component.spec.ts`, `saved-ai-keys.component.spec.ts`) |
| OpenAI's answers | Reasoning items and `commentary` messages are passed over; no final message, two, an unknown phase, a tool call, a refusal, a cut-off answer or the echoed key is refused (`OpenAiProviderTest`) |
| Live provider | None for OpenAI. The owner has no key, and the page says that nobody has tried it |

**Step 2** adds one fixed destination, `https://api.anthropic.com/v1/messages`, and `GET …/v1/models/{model}` on the same host to check a key while it is saved. Its evidence:

| Scenario | Evidence |
| --- | --- |
| Off until named | Its model setting alone offers nothing (`AiCatalogTest`) |
| Only the fixed address | The test seam takes no other host, path, query or `https` loopback, and a model name that could change the key check's address makes no request (`AnthropicProviderTest`) |
| What it receives | The 11 policy facts or the delimited text, the fixed instruction and Keynest's schema, in documented fields only; the key only in `x-api-key`, never in the body or reused (`AnthropicProviderTest`) |
| What comes back | Every stop reason but `end_turn`, a tool call, two texts, extra fields, an oversized answer or the echoed key is refused; thinking blocks are passed over unread (`AnthropicProviderTest`) |
| Errors and retry | Each documented status gives a fixed code without the provider's text. A 529 gets one more attempt, and `x-should-retry: false` none, for every provider (`AnthropicProviderTest`, `GeminiProviderTest`) |
| Nothing logged | The T11 log canary also runs this adapter, with a normal answer and an error that echoes the text and the key (`SecretCanaryLoggingHttpContract`) |
| Key check | One read-only request without a body, never sent again, with no redirect or proxy (`AiKeyCheckTest`) |
| Live provider | No answer from a model: the owner has no key, and the page says that nobody has tried it. The key check's request with a made-up key was answered 401 on December 31, 2026 |

**Step 3** adds five fixed destinations, each with one address on the same host to check a key: `api.mistral.ai`, `api.groq.com`, `openrouter.ai`, `api.moonshot.ai` and `api.deepseek.com`. Its evidence:

| Scenario | Evidence |
| --- | --- |
| Off until named | None is offered by default or by its model setting alone, and an operator's settings reach the page in one order (`AiCatalogTest`, `AiHostedProvidersIntegrationTest`) |
| Only the fixed address | Each entry's test seam takes no other host, path or query; the key check stays on the same server; a wrong model name makes no request (`ChatProviderTest`, `OpenAiProviderTest`) |
| What they receive | The 11 policy facts or the delimited text, the fixed instruction and Keynest's schema, in fields the provider documents; the key only in `Authorization` (`ChatProviderTest`, `OpenAiProviderTest`) |
| OpenRouter's companies | Every request asks for zero data retention, no data collection and support for every field (`ChatProviderTest`) |
| What comes back | Any other `finish_reason`, no choice or two, a tool call, a refusal, content that isn't text, extra fields, an oversized answer or the echoed key is refused; reasoning is passed over unread (`ChatProviderTest`) |
| Key check | One read-only request without a body, of which only the status is read, so a long list of models doesn't matter (`AiKeyCheckTest`) |
| Nothing logged | The T11 log canary runs both shared adapters, with a normal answer and an error that echoes the text and the key (`SecretCanaryLoggingHttpContract`) |
| Live provider | None. The owner has no keys, the maintainer's computer can't reach these addresses, so no made-up key was sent, and the page says that nobody has tried them |

**Step 4** adds the first destinations that aren't fixed in code: up to five servers that the operator, and nobody else, sets. This is the separate design that this ADR asks for. Its evidence:

| Scenario | Evidence |
| --- | --- |
| Off until set, and only by the operator | None by default. A wrong, missing or repeated setting means that server isn't offered, and the log names the setting without its value (`OwnServerTest`). The page never gets an address (`AiOwnServerIntegrationTest`) |
| Only the right kind of address | Each allowed and refused range, IPv4 and IPv6, with cloud metadata, mapped, NAT64, 6to4 and Teredo addresses (`ServerNetworkTest`); a name with one good and one bad address, and a public name that points inside, get no request (`OwnServerProviderTest`) |
| Checked at each request | The name is looked up again before every request and before the second attempt; with `http` the request goes to the checked address (`OwnServerProviderTest`) |
| The right server | With `https`, a certificate that isn't trusted or doesn't match the name gets nothing, not even the key (`OwnServerProviderTest`) |
| The key | Never over plain `http` except to this computer, also when `localhost` points elsewhere; a request with a key to a server that needs none is refused before any call (`OwnServerTest`, `OwnServerProviderTest`, `AiOwnServerIntegrationTest`) |
| What comes back | JSON in a code block, prose, missing or extra fields, an oversized answer and the echoed key are refused; nothing is repaired; a redirect isn't followed (`OwnServerProviderTest`) |
| Slow servers | 60 seconds at most, one request at a time for all of them, and the other providers keep their place (`OwnServerProviderTest`, `AiCoreTest`) |
| Nothing logged | The T11 log canary runs this adapter too, and looks for the server's name as well (`SecretCanaryLoggingHttpContract`) |
| A real model | A GitHub job runs the Compose setup with `qwen2.5:1.5b` (`own-model.yml`) |

**Step 5** adds five fixed destinations in the same way as step 3: `api.grok.com`, `api.together.ai`, `api.fireworks.ai`, `api.cerebras.ai` and `api.z.ai`. The same tests run over them (`AiCatalogTest`, `AiHostedProvidersIntegrationTest`, `ChatProviderTest`, `OpenAiProviderTest`, `AiKeyCheckTest`). Where a page asks for something the others don't, such as the schema in the instructions, a test shows that only that provider gets it, and every answer passes the same checks. No key is sent to Z.ai before its first use. No live provider was asked.

**Amended by [ADR-0045](ADR-0045-breach-helper.md) (owner decision D45, December 31, 2026).** The scalar-projection rule gains a second free-text field, a breach email the owner pasted with private details taken out, and the answer may hold names that stand in that text. No new destination. Its evidence:

| Scenario | Evidence |
| --- | --- |
| Disabled (either switch off), anonymous, invalid body or key, over budget | `AiBreachNoticeIntegrationTest`, `AiRulesSuggestionDisabledIntegrationTest`, and `AiCoreTest` for the shared admission: a fixed error with zero provider calls |
| Input | Links, email addresses, saved usernames, long numbers, codes and greeting names are gone from twelve made-up emails and from hard inputs, and cleaning again changes nothing (`BreachNoticeCleanerTest`); a text that isn't clean reaches no provider (`AiBreachNoticeIntegrationTest`); each adapter sends exactly the text in a delimited data block (`OpenAiProviderTest`, `GeminiProviderTest`, `AnthropicProviderTest`, `ChatProviderTest`), a server of the operator's own included (`AiOwnServerIntegrationTest`) |
| Output | Strict fixed fields; a wrong type, value or field, a name over 100 characters or the key is refused (`BreachFieldsTest`); a name, site or year that doesn't stand in the sent text is dropped (`AiBreachNoticeIntegrationTest`) |
| What the owner sees | The exact text before it goes, in a box that is what is sent, and the search only on the owner's press (`breach-check.component.spec.ts`) |
| Logs | The T11 canary covers a pasted email, a searched company and a refused answer at TRACE (`SecretCanaryLoggingHttpContract`) |
| Live provider | None. The [success test](../../design/ai/breach-helper-success-test.md) needs the owner's key, and the page says that nobody has tested it |

**Amended by [ADR-0046](ADR-0046-fix-refused-rules.md) (owner decision D47, January 1, 2027; built as its step 2).** The scalar-projection rule gains a third free-text field, the error a website showed when it refused a password, and the answer may hold the fields themselves. No new destination. Its evidence:

| Scenario | Evidence |
| --- | --- |
| Disabled (either switch off), anonymous, invalid body or key | `AiRulesErrorIntegrationTest`, `AiRulesSuggestionDisabledIntegrationTest`, `AiDisabledIntegrationTest` for the main switch, and `AiCoreTest` for the shared admission: a fixed error with zero provider calls. This switch turns on no other use (`AiRulesErrorIntegrationTest`) |
| Input | A request with a field for the rules in use, the item or the password is refused whole. An email address, a link, more than 1,000 characters or the data marker reaches no provider (`AiRulesErrorIntegrationTest`, and `PastedErrorTest` with the examples that `read-error.spec.ts` shares). Each adapter sends exactly the error in a delimited data block, with this use's own instruction (`OpenAiProviderTest`, `GeminiProviderTest`, `AnthropicProviderTest`, `ChatProviderTest`), a server of the operator's own included (`AiOwnServerIntegrationTest`) |
| Item data | The page sends the provider's ID and the error, and nothing else, from an item with its own rules, address, username and password (`read-error.component.spec.ts`) |
| Output | The strict fields of ADR-0039 §7 (`RulesFieldsTest`). Words in a symbol list, contradictions and values the form can't hold don't get through (`AiRulesErrorIntegrationTest`), and tidying the fields changes no rule in 50,000 random cases (`StatedRulesTidiedTest`) |
| What the owner sees | The form filled in, and the changes, before anything applies (`read-error.component.spec.ts`) |
| Logs | The T11 canary covers a pasted error, the rules read from it, a refused answer and a refused text at TRACE (`SecretCanaryLoggingHttpContract`) |
| Live provider | None. The [success test](../../design/ai/fix-rules-success-test.md) needs the owner's key, and the page says that nobody has tested it |

## Context and observed source

At `24727e837d771e247230f41e78ab17128f4ee1ec`, [ADR-0010](ADR-0010-ephemeral-byok-policy-explanation.md) governs authenticated, default-off explanation of one built-in policy. [AiExplanationService](../../../apps/manager-api/src/main/java/dev/keynest/manager/ai/AiExplanationService.java), [PolicyFacts](../../../apps/manager-api/src/main/java/dev/keynest/manager/ai/PolicyFacts.java) and [OpenAiProvider](../../../apps/manager-api/src/main/java/dev/keynest/manager/ai/OpenAiProvider.java) implement a scalar projection, request-scoped credential and fixed HTTPS destination. The [backend contract](../../api/policy-explanations.md) records mock tests and remaining live-provider verification. The Account settings explanation UI exists; it is not an agent gateway or policy-editing capability.

M1 requires a separate egress-path design before M2 human-reviewed policy proposals. Provider independence must not become client-selected destinations, arbitrary prompt data or credential forwarding. This proposal extends the review framework; it makes no claim that every future control below already exists.

## Decision

### Data and authority

Every AI use case gets an explicit scalar request projection, output schema and disclosure screen. Reuse the minimal built-in-policy explanation projection initially. Custom-policy proposals need a separately approved projection/diff contract: no automatic serialization of domain objects, descriptions, regexes, denylists, user free text, account identity, Vault metadata, candidate passwords, envelopes, files or credentials. Reject unknown input/output fields. New data categories require review before transmission, even when the user owns the data.

Model output remains untrusted text or a bounded proposal. It cannot call tools, select destinations, change configuration, authorize access or approve itself. A later proposal must pass the existing deterministic schema/policy validation and a separate human-confirmed version-bound apply step. Treat prompt injection as a reason to restrict capabilities, not something instructions or a detector can reliably eliminate. Vault/core operations remain independent of AI availability.

### Three distinct credential domains

| Credential | Allowed recipient and use |
| --- | --- |
| Manager session bearer | Keynest authentication only; never provider headers, prompts or model context |
| Per-invocation provider credential | The selected registered adapter's expected authorization header only; never a grant to Keynest data |
| Vault encryption keys and saved secrets | Existing trusted Vault/crypto process only; never AI payloads or AI credential storage |

Preserve ephemeral BYOK. No server-wide provider credential, browser/server persistence, readback, background key validation or cross-request/provider reuse. Clear owned mutable buffers/input state on completion/cancellation where possible; do not promise erasure of runtime String/HTTP/browser copies. A key-reflection check is defense in depth, not a guarantee against a provider that encodes or transforms it.

### Destination and network policy

Keep registered adapters with code-reviewed exact HTTPS origin/path and operator-reviewed model configuration. Clients select provider IDs, never URLs, hosts, ports, paths, headers, proxies or redirects. TLS hostname/certificate verification stays enabled. Disable redirects and inherited proxies; do not fetch URLs, tools, attachments or callbacks suggested by output. The current loopback mock seam remains test-only, not a production endpoint setting.

Fixed hostnames still depend on DNS, TLS, routing and operator infrastructure. They do not prove network isolation. Deployment must restrict outbound traffic independently, including metadata/private/link-local destinations, and account for IPv4/IPv6 and DNS changes. For the existing public provider, require a reviewed public destination path; do not rely on a one-time DNS lookup followed by an unchecked connection. Any future custom/private provider or outbound gateway requires its own approved destination-resolution/connection-binding, authentication, certificate, proxy and network-policy design with tests. Reusing the current adapter with an arbitrary URL is rejected.

### Bounds, failures and retention

Retain ADR-0010's current ceilings and its retry rule: at most one more attempt, only after a 502, 503, 529 or refused connection (ADR-0039 §7, ADR-0042 §7), and never when the answer says `x-should-retry: false`. A new adapter/use case must use the same or lower reviewed body/output/time/concurrency/rate bounds until separately approved; do not multiply invocation budgets through parallel fan-out. Admission and authorization happen before acquiring provider resources. Bound reads while receiving, reject unexpected encodings/shape, and cancel local work on timeout/interruption. Client cancellation does not guarantee upstream cancellation or prevent billing; a lost response must not trigger automatic replay.

Keep stable sanitized errors and fixed action/outcome events. Never retain prompts, completions, credentials, provider request IDs or sensitive data in logs, HTTP wire capture, traces, APM, crash artifacts or support bundles. This includes proxies/collectors outside the application. No automatic conversation history, retrieval or cache. Provider retention/training and pricing terms must be reviewed for the actual account/model when live verification is approved; request flags alone do not establish zero retention or a monetary cap.

## Required evidence before implementation/enablement

| Scenario | Required result |
| --- | --- |
| Disabled, anonymous, invalid body/provider/policy/key, over budget | Zero adapter/network calls; core workflows work |
| Secret-bearing unknown fields, mixed users/keys/providers, concurrent calls | Projection excludes sentinels; credentials never cross requests or destinations |
| Redirect, injected URL/header/proxy, private/metadata/DNS change | Refused by the reviewed connection/network boundary; no credential sent to another destination |
| Slow/oversized/encoded/refusal/tool/malformed response | Bounded cancellation/refusal, sanitized error and no retry (a retry follows only a 502, 503, 529 or refused connection) |
| Exact/transformed secret reflection, malicious instructions | No privileged effect; reflection handling/redaction limits explicit; output never executable |
| Failure through browser, API, adapter and collector | No credential/prompt/body in retained diagnostics; inspect synthetic sentinels only |
| Unavailable provider or interrupted request | Core unaffected; uncertainty/billing limits shown; no automatic replay |

Use deterministic fake adapters and isolated mock servers first. A live smoke still needs an explicit provider/model, dedicated test credential, disclosure and cost decision outside CI artifacts. Passing a mock, static analyzer or documentation review cannot substitute for that approval/evidence.

## Alternatives, consequences and review gates

Arbitrary user endpoints and inherited proxy configuration are deferred: they enlarge SSRF/credential disclosure beyond the accepted adapter. Persistent BYOK keys and a shared gateway are deferred pending custody, retention and tenant-isolation ADRs. A network allowlist complements application checks; it does not replace payload minimization or provider trust.

No migration or runtime change follows from this proposal; rollback is a documentation revert and AI remains default-off. Before M2 proposals are enabled, require M1 exit, acceptance of this ADR, a reviewed proposal/apply contract, exact-source adversarial tests and explicit enablement approval. This proposal does not accept remaining threat-model risks.

## References and scope

- [Standards spike and applicability](../../design/ai-agent/STANDARDS_SPIKE.md), including primary OWASP SSRF guidance checked November 27.
- [AI architecture](../../design/ai-and-agents.md), [threat model](../../security/threat-model.md), [roadmap M1/M2](../../contributing/project/roadmap.md#m1--hardening).
- [Agent trust decision](ADR-0020-agent-trust-boundaries.md) is separate: an AI credential never becomes agent identity or authority.
