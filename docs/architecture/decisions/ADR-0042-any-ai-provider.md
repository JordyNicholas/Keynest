# ADR 0042 — Any AI provider, chosen by the user

## Status

**Accepted** — December 31, 2026 (America/Sao_Paulo; #617, owner decision D42). It is step 2 of the [AI plan](ADR-0038-ai-plan.md), widened at the owner's request. Each build step changes where AI data can go, so each needs the owner's yes before it merges. **All five steps are built** (OpenAI repaired, the provider list, the tried label and the data notices; then Anthropic; then Kimi, DeepSeek, Mistral, Groq and OpenRouter; then [servers of your own](../../operators/ai-own-server.md); then Grok, Together AI, Fireworks AI, Cerebras and Z.ai). It amends [ADR-0010](ADR-0010-ephemeral-byok-policy-explanation.md), [ADR-0019](ADR-0019-ai-egress-boundaries.md), [ADR-0038](ADR-0038-ai-plan.md), [ADR-0039](ADR-0039-policy-help.md), [ADR-0040](ADR-0040-gemini-provider.md) and [ADR-0041](ADR-0041-saved-ai-keys.md) as §8 says, each part once its step is built.

**What the owner asked for, December 31, 2026:**

- "I would prefer to design for other providers: Anthropic, OpenAI, and my own model."
- For the own model, both a computer at home and a hosted server. The owner has no Anthropic or OpenAI key and runs no local model, so can't test them: "we can base the implementation on what we built for Gemini as the standard and expand this to other providers", and "the more options of AI providers we cover on Keynest, the better".
- "Kimi, DeepSeek, and any AI tools that make sense here. My thought is that Keynest accepts AI regardless of it's provider, keeping the decision of which one to use for the user."

**Already settled by the owner.** The maintainer suggested one limit: users pick from a reviewed list, and only the person running the server can add another address, because a user who could type one could point the server at private systems. The owner answered "Agreed." That settled the limit, not the rest of this design.

**Owner decision, December 31, 2026 (D42).** The maintainer summarized the design with its build order, what the OpenAI code can't do today, which providers may train on what is sent, and the choice between labelling untried providers and hiding them, and suggested accepting it as written. The owner answered: "Accept the design". So untried providers may be offered with the label in §6, once the operator names them, in the build order below.

No new AI feature is in this ADR. The two existing ones, the policy explanation and the rules suggestion, get more providers.

**Owner decision, January 1, 2027.** The maintainer asked whether to leave step 5 out for now, because an operator can already add most of those providers as in §4. The owner answered: "Build all five". They were built in one PR instead of one each, so that the owner approves once.

## Context

### What works today

- One port, `AiProvider`, with two adapters: `GeminiProvider` and `OpenAiProvider`. Each has one address fixed in code. The operator turns a provider on by setting its model.
- Gemini has run with a real key. It passed the [success test](../../design/ai/policy-help-success-test.md) on December 31 with 16 of 20, exactly the bar, and Google accepted a saved key the same day.
- Saved keys (ADR-0041) work for any adapter: one key per owner and provider, sealed and bound to that provider.

### OpenAI was in the code but probably didn't work

Before step 1, the adapter had only ever met mock servers. Compared with OpenAI's current documentation, it had three gaps:

1. **It refused normal answers.** `OpenAiProvider.read` accepted only an answer whose `output` has exactly one item. OpenAI [warns](https://developers.openai.com/api/docs/guides/text.md) that the array "often has more than one item in it", including data about reasoning. A developer [reported](https://community.openai.com/t/gpt-6-luna-occasionally-returns-an-additional-message-item-for-structured-outputs/1401886) `gpt-6-luna` answering with two messages, working notes marked `commentary` and then the JSON marked `final_answer`, with reasoning off.
2. **It never turned reasoning down.** Current models [reason at `medium` by default](https://developers.openai.com/api/docs/guides/reasoning.md), and reasoning counts against the adapter's 512 output tokens.
3. **A used-up quota looked like an outage.** HTTP 429 answered `AI_UNAVAILABLE`, where Gemini's answers `AI_RATE_LIMITED`.

Saved keys cover OpenAI, but how OpenAI answers the key check is unverified, as ADR-0041 says. No success test has run with it.

## Decision

### 1. The principle

**Keynest's AI works with any provider, and the user chooses which.** Three roles follow from it:

| Who | Decides |
| --- | --- |
| Keynest's code | Which hosted providers are on the reviewed list, and each one's exact address |
| The operator | Whether AI is on, which listed providers to offer, and any server of their own to add |
| The user | Which offered provider to use, with their own key, after seeing where the text goes |

With more than one provider offered and no saved key, Manager Web selects none in advance. Before step 1 it selected the first.

ADR-0038's fixed rules hold, apart from the size, time and retry limits amended in §8: the person decides, secrets never reach a model, two parsers run before anyone sees a proposal, no item names, addresses or usernames go to a provider, and AI is off by default.

### 2. Why users don't type addresses

| | Reviewed list, plus servers the operator adds (**chosen**) | Users type any address |
| --- | --- | --- |
| Reaching private systems (SSRF) | Users can't choose a destination at all | Any account, or a stolen session, could make the server call the database host, a router or a cloud metadata address, and learn from errors and timing |
| Stealing a key | A key goes only to the address reviewed for its provider | A look-alike address collects the key a user pastes. A changed address could redirect a saved one |
| Knowing the terms | Every listed provider has a reviewed data notice | Keynest can say nothing about where the text goes |
| Freedom | The list, and anything the operator adds | Any address |

Someone who runs Keynest for themselves is also the operator, so they lose nothing.

### 3. The reviewed list

Two shapes of API cover nearly every provider, so the list needs three adapters, not one per company:

- **OpenAI's Responses shape:** the existing adapter, repaired (§7).
- **The Chat Completions shape,** which most others copy: one new shared adapter.
- **Anthropic's Messages shape:** one new adapter.

Gemini keeps its own. A listed provider that uses a shared shape is **one entry in code**: ID, name, exact address, key header, model, how to turn thinking down, how it takes a schema, the key check and the data notice. No setting can change its address. A model name goes only in the request body for these entries, so it may hold `/` and `:`, as Groq's and OpenRouter's do. Where the key check needs the model in its address, today's stricter pattern stays.

| Provider | Shape | JSON that follows the schema | Order |
| --- | --- | --- | --- |
| **OpenAI** | Responses | Enforced ([docs](https://developers.openai.com/api/docs/guides/structured-outputs.md)) | Step 1 |
| **Anthropic** | Messages | Enforced, with rare exceptions ([docs](https://platform.claude.com/docs/en/build-with-claude/structured-outputs)) | Step 2 |
| **Kimi** (Moonshot AI) | Chat | Enforced by default ([docs](https://platform.kimi.ai/docs/api/chat)) | Step 3 |
| **DeepSeek** | Responses | Offered; strictness not documented ([docs](https://api-docs.deepseek.com/api/create-response.md)). Its Chat API takes no schema | Step 3 |
| **Mistral** | Chat | Offered with `strict` ([docs](https://docs.mistral.ai/inference/conversations/structured-output/custom.md)) | Step 3 |
| **Groq** | Chat | Enforced on some listed models ([docs](https://console.groq.com/docs/structured-outputs.md)) | Step 3 |
| **OpenRouter** | Chat | Depends on the company behind it ([docs](https://openrouter.ai/docs/guides/features/structured-outputs.md)) | Step 3 |
| **Grok** (SpaceXSI, formerly xAI) | Responses | Offered with `strict` ([docs](https://docs.grok.com/developers/model-capabilities/text/structured-outputs.md)) | Step 5 |
| **Together AI** | Chat | Offered with `strict` ([docs](https://docs.together.ai/reference/chat-completions)) | Step 5 |
| **Fireworks AI** | Chat | Offered; `strict` not documented ([docs](https://docs.fireworks.ai/structured-responses/structured-response-formatting.md)) | Step 5 |
| **Cerebras** | Chat | Enforced with `strict` ([docs](https://inference-docs.cerebras.ai/capabilities/structured-outputs.md)) | Step 5 |
| **Z.ai** | Chat | Plain JSON only, so the instructions carry the schema ([docs](https://docs.z.ai/guides/capabilities/struct-output.md)) | Step 5 |

- **OpenRouter** is one address in front of many companies' models, so it gives the widest choice for one review. Keynest always [asks it](https://openrouter.ai/docs/guides/routing/provider-selection.md) for companies with zero data retention (`zdr`), that don't collect user data (`data_collection: "deny"`) and that support the schema (`require_parameters`). Companies that may keep text only to prevent abuse still qualify, unless the user's own OpenRouter account is set to "ZDR only". The notice says so.
- **Grok** waited until its address was settled. It is: the company, now called SpaceXSI, moved its API from `api.x.ai` to `api.grok.com` in December 2026. Its ID is `xai`, because `grok` is one letter from `groq`, another company.
- **Not on the list:** Alibaba's Qwen, Azure OpenAI, Amazon Bedrock and Google Vertex AI. Their addresses differ per customer or their requests need signing, so there is no fixed address to review. An operator can add one as in §4 if it speaks the Chat shape with a plain key, as Alibaba's documentation describes.

**Adding the next provider** is then one entry, its data notice, the documented examples as test fixtures and a guide row. One test suite runs over every entry. It is still a new destination, so it still needs the owner's yes.

**Turning providers on.** `KEYNEST_AI_PROVIDERS` takes a list of names, such as `anthropic,kimi,deepseek`. It is empty by default, so an upgrade sends nothing anywhere new. There is no `all`, so the operator always names a provider before anyone can send text to it; the guide gives the full list to copy. Each entry names a reviewed model, and `KEYNEST_AI_<ID>_MODEL` replaces it. The two settings that exist today, `KEYNEST_AI_OPENAI_MODEL` and `KEYNEST_AI_GEMINI_MODEL`, keep turning their provider on by themselves.

### 4. A model of your own

The operator can add up to five servers, at home or hosted. Each speaks the Chat Completions shape, which [Ollama](https://docs.ollama.com/api/openai-compatibility.md), [LM Studio](https://www.lmstudio.ai/docs/developer/openai-compat/structured-output), [vLLM](https://docs.vllm.ai/en/stable/features/structured_outputs/) and llama.cpp's server offer.

| Setting (`KEYNEST_AI_CUSTOM_0_…` to `_4_…`) | Meaning |
| --- | --- |
| `NAME` | What users see |
| `URL` | Scheme, host, port and base path, such as `http://ollama:11434/v1`. Keynest adds `/chat/completions`. A base path holds only letters, digits, `-`, `_`, `.` and `/`, with no `..`. A query, user name or fragment is refused |
| `MODEL` | Sent in the body, never in the address, so names like `qwen3:8b` are allowed |
| `NETWORK` | `private` or `public`. No default |
| `KEY` | `none`, or `user` when the server needs one |

Only environment settings set these, so no page or account can. A wrong setting means that server isn't offered, with one log line that names the setting and not its value. The same goes for a second server with the same address and model, and for a `NAME` that isn't 1 to 40 characters. Keynest still starts.

**Binding the destination** (what ADR-0019 asks for before any such address):

- **`private`** allows `http` or `https`, and only loopback and private addresses: `127/8`, `::1`, `10/8`, `172.16/12`, `192.168/16`, `100.64/10`, `fc00::/7`.
- **`public`** needs `https`, a certificate that checks out and `KEY=user`, and allows only global unicast addresses.
- **Always refused:** link-local addresses, which include the usual cloud metadata one (`169.254.169.254`); the metadata addresses inside allowed ranges, at least `fd00:ec2::254` (AWS), `fd20:ce::254` (Google), `100.100.100.200` (Alibaba) and `168.63.129.16` (Azure), checked against each cloud's documentation again when this is built (done on December 31, 2026, which added AWS's other addresses beside its own, and those of Oracle, Scaleway, Akamai and, as cloud-init knows it, Alibaba over IPv6); multicast, broadcast and unspecified addresses; and the IPv6 ranges that carry an IPv4 address (NAT64, 6to4, Teredo). Java already turns an IPv4-mapped address into IPv4, and it is judged as that.
- **Checked before every request, not once.** Keynest looks the name up, and refuses if any address in the answer is of the wrong kind.
  - **With `http`** it puts the address it just checked in the request's address, so nothing is looked up again. The server then sees that address and not its name in the `Host` header. A server that needs its name there has to use `https`.
  - **With `https`** Java looks the name up a second time, so a DNS answer that changes in between can still cause a connection and a failed handshake with a wrong host. The certificate must match the configured name before the request, the text or the key is sent. A certificate from a private authority works once the operator adds that authority to Java's trust store. Checking is never turned off.
  - **An open connection may be reused** only to the same server, by a client that no other provider shares.
- **The operator's network rules still matter.** ADR-0019 asks for limits on outgoing traffic outside Keynest too. The guide says to allow just the model server's address.
- **As for every provider:** no redirects, no inherited proxy, the same answer limit, and at most one more attempt.
- **A key never travels over plain `http`,** except to the same machine.
- **A saved key follows the address.** A server's ID is `custom-` and the first 25 hex digits of a SHA-256 digest of its address and model, 32 characters in all, which is what the table and the page allow. ADR-0041 binds a saved key to that ID, so after a change the old key can't be opened for the new address. The Account page lists it as "a server that is no longer offered", with **Remove**, and it is deleted after 90 unused days. No migration is needed. *As built:* a server without keys is known only by its place, such as `custom-place-0`. It has no saved keys to bind, and signed-in users see the ID, so a digest would let them check guesses of the address.

**Who is trusted.** The operator, who can already read everything the server handles. The model's server isn't: its answers pass the same strict checks as any provider's.

**Limits that differ.** A home computer can be slow to load a model, so a custom server gets 60 seconds in all, not 15, and all custom servers together get one request at a time, so that they can't take both of Keynest's two AI places.

**When a server ignores the schema.** Every custom server gets `max_tokens: 2048`, `stream: false`, the schema in `response_format` and no thinking setting, because servers differ there; the guide recommends a model that doesn't think. Keynest puts the schema in the instructions as well. `RulesFields` already refuses anything but the exact fields. Keynest doesn't repair an answer, such as JSON inside a code block. The user sees the usual "couldn't read" message.

**A local server may not stay local.** Ollama also offers models that run in [its own cloud](https://docs.ollama.com/cloud.md), under names that end in `:cloud` or `-cloud`. Keynest refuses such names, and the guide says to set [`OLLAMA_NO_CLOUD=1`](https://docs.ollama.com/faq.md). Keynest can't see what a server does with the text, and the page says so.

### 5. What the user sees before sending

Under the provider choice, the page shows a short data notice: who runs it, where, whether it trains on the text, how long it keeps it, a link to the terms and the date Keynest checked them. Where the terms don't say, the notice says that. The notices live in code beside the address, so neither can change without review.

These are drafts from each provider's own pages, as read on December 31, 2026, and on January 1, 2027, for step 5's five. **Each is read again in full when its entry is built.**

| Provider | Trains on it | Keeps it | Where |
| --- | --- | --- | --- |
| Anthropic | No, under its [commercial terms](https://www.anthropic.com/legal/commercial-terms) | [Up to 30 days](https://privacy.claude.com/en/articles/7996866-how-long-do-you-store-commercial-api-data), or 2 years if flagged as misuse | [Stored in the US; the model may run anywhere](https://platform.claude.com/docs/en/manage-claude/data-residency) unless the workspace says otherwise |
| OpenAI | [No, unless you opt in](https://developers.openai.com/api/docs/guides/your-data) | Up to 30 days in abuse logs | To check |
| Google Gemini | Free tier: yes. Paid tier: no (ADR-0040) | Limited time on the paid tier | To check |
| Kimi | Its [policy](https://platform.kimi.ai/docs/agreement/userprivacy) says yes, with opt-out by contacting them. It excludes data handled for enterprise customers | No fixed period given | Names no country |
| DeepSeek | Its [policy](https://cdn.deepseek.com/policies/en-US/deepseek-privacy-policy.html) says yes, with opt-out by email. It doesn't mention the API by name | As long as you have an account | China |
| Mistral | [Free plan: may be](https://help.mistral.ai/en/articles/450104-how-can-i-try-the-api-for-free-with-the-experiment-plan). Otherwise subject to your opt-out | [30 days](https://legal.mistral.ai/terms/privacy-policy) | Mostly European Union |
| Groq | [Not without permission](https://console.groq.com/docs/legal/services-agreement) | [Not by default](https://console.groq.com/docs/your-data.md), or up to 30 days for reliability and abuse | To check |
| OpenRouter | [Not unless you opt in](https://www.openrouter.ai/docs/guides/privacy/data-collection) | Not by default. The company behind it may keep text to prevent abuse, unless your OpenRouter account is set to "ZDR only" | Depends on the company behind it |
| Grok | [Not without permission](https://docs.grok.com/developers/faq/security) | 30 days, for auditing | No region promised |
| Together AI | [Not unless the organization opts in](https://docs.together.ai/docs/administration/privacy) | [Not by default](https://docs.together.ai/docs/zero-data-retention), apart from data computed from it for up to 24 hours | No fixed place named |
| Fireworks AI | [Not unless you opt in](https://fireworks.ai/privacy-policy) | Not by default for open models, apart from a [cache of up to 24 hours](https://fireworks.ai/security) | One of seven named countries |
| Cerebras | [No, its terms don't let it](https://www.cerebras.ai/terms-of-service) | [No](https://www.cerebras.ai/privacy-policy), apart from a [cache in memory](https://inference-docs.cerebras.ai/capabilities/prompt-caching) for up to an hour | The United States and other countries |
| Z.ai | [Only to prevent abuse, for safety or to act on feedback](https://docs.z.ai/legal-agreement/terms-of-use). It may use the text to improve its services | As long as needed. No fixed time given | Generally Singapore |
| A custom server | "Your Keynest operator set up this server. Keynest can't see what it does with your text." | The same | The name the operator gave it, and whether the network is private. Not its address, which could reveal internal names to every user |

Only two things are ever sent: the website's rule text the user pastes, or the 11 facts of a built-in policy.

### 6. Honest about what hasn't been tried

The owner can't test most of these. So a provider and model pair has one of two states, kept in code:

- **Tried:** a success test with a real key is recorded. Today that is only Gemini with `gemini-3.5-flash-lite`.
- **Not tried yet:** the page says "Keynest hasn't tried this provider with a real key yet. Check the result carefully, and tell your operator if it fails." A custom server always has this state.

**The maintainer suggests offering untried providers with that label.** The operator has to name them, the user has to choose them, and every answer passes the same strict checks, so a wrong adapter fails with an error or shows rules the user reviews before use. It can't change the Vault.

**What stands in for a real key:**

1. **Contract tests against documented answers.** For each entry, a mock server answers with the examples from the provider's own pages, with page and date recorded: success, reasoning beside the answer, refusal, cut-off answer, wrong key, quota and overload. It also rejects any request field the provider doesn't document.
2. **One request with a made-up key.** Run by the maintainer once per provider and recorded, as done for Google in #613. It hasn't been sent to OpenAI or to the providers of steps 3 and 5: the maintainer's computer can't reach their APIs. Anthropic's was, once, on December 31, 2026, as the key check: it answered 401 `authentication_error` with `x-should-retry: false`, as documented. It shows that the address and certificate are right and how a refused key is answered. It doesn't prove that a good key works, or that the header is the right one. It costs nothing and needs no account.
3. **A real model in the project's own checks, for the custom path.** A manually started GitHub job runs a small open model in a container beside Keynest's API. It proves the private address binding, the request and a real model's answer, for free and without the owner. The image and the model file are pinned by digest, and the job has no secrets. The 20 texts run too, but a small model's score is recorded, not required. **[needs verification]:** that a small model answers within 60 seconds on such a machine. It also runs on a pull request that changes the setup itself.

**Moving to tried.** Anyone with a key can run the existing script, which step 1 teaches to take any offered provider. The bar stays 16 of 20, the first complete run counts, and the result page names the provider and model. The current 20 texts may be used for each provider as long as the shared instructions and fields haven't changed since run 3, because nothing was tuned on them. A change to those needs 20 new texts. A pair that runs and misses the bar loses the rules suggestion and keeps the explanation.

**If the owner wants to try some for free:** Groq's [free plan](https://console.groq.com/docs/rate-limits) is the simplest way to try the shared adapter with a real key. Mistral has a [free plan without a card](https://help.mistral.ai/en/articles/450104-how-can-i-try-the-api-for-free-with-the-experiment-plan), but may train on what is sent to it. OpenRouter has [free models](https://openrouter.ai/docs/faq), but few may meet the data limits Keynest asks for, so a failure there says little about the adapter.

### 7. The adapters

**All of them** keep Gemini's rules: the shared transport, no tools, no streaming, no earlier turns, a strict answer reader, and only fixed error codes, never a provider's text. Two rules change for all:

- **Room for models that always think.** The limit stays 512 output tokens where thinking can be turned off. Some models, such as Kimi's K3 series, always think, and thinking counts against the limit. Their entries ask for the least thinking and allow 2,048. As `GeminiProvider` does today, each entry has a small table of model families and their thinking setting. A model the table doesn't know gets no thinking setting and the higher limit, so an operator's existing `KEYNEST_AI_OPENAI_MODEL` keeps working. The models Gemini's table already knows keep 512, as run 3 used. For listed providers, the time and answer-size limits don't change.
- **Retry.** An answer with `x-should-retry: false` is never retried. Anthropic's 529, "temporarily overloaded", counts like the 503 that already gets one more attempt.

**OpenAI, repaired.** It turns reasoning off for the models whose own page says it can be, `gpt-6-luna` and `gpt-6-sol`. It accepts `reasoning` items, and messages whose [`phase`](https://javadoc.io/static/com.openai/openai-java/4.42.0/com/openai/models/responses/ResponseOutputMessage.Phase.html) is `commentary`, without reading them. It needs exactly one other message, with `phase` absent or `final_answer`. Any other item is refused. HTTP 429 answers `AI_RATE_LIMITED`. The suggested model is `gpt-6-luna`, the [cheapest current one](https://developers.openai.com/api/docs/models/gpt-6-luna.md), which allows reasoning to be off. OpenAI lists no dated version of it, so it can change without notice.

**DeepSeek** uses the same adapter without `store` and `strict`, which its page doesn't document, and with effort `none`. Its entry says which fields to leave out.

**Anthropic.**

- `POST https://api.anthropic.com/v1/messages`, with the key in `x-api-key` and [`anthropic-version: 2026-10-21`](https://platform.claude.com/docs/en/api/versioning). Read again when built: Anthropic's [overview](https://platform.claude.com/docs/en/api/overview) now calls `x-api-key` a legacy fallback for `Authorization: Bearer`, and accepts both. Keynest keeps `x-api-key`, which every example still uses, until it is withdrawn.
- The fixed instruction goes in `system`, the same single user message as the other adapters, and the schema in `output_config.format`. The schema fits Anthropic's [limits](https://platform.claude.com/docs/en/build-with-claude/structured-outputs/schema-rules): it has five fields that may be null, and [16 are allowed](https://platform.claude.com/docs/en/build-with-claude/structured-outputs/earlier-models).
- An answer counts only with `stop_reason: "end_turn"` and exactly one text block. Thinking blocks before it are skipped. A refusal, a cut-off answer or `schema_enforcement_failed`, which only later models give, is `AI_INVALID_OUTPUT`.
- [Errors](https://platform.claude.com/docs/en/api/errors): 401 and 403 mean a refused key, 429 a limit, anything else unavailable. A billing problem is 402, and a spending limit is 400 or a 429 that keeps coming back, so the guide explains them.
- The key check is [`GET /v1/models/{model}`](https://platform.claude.com/docs/en/api/models/retrieve): 200 accepts, 401 refuses, anything else saves unchecked.
- The suggested model is `claude-haiku-5-5`, with [thinking turned off](https://platform.claude.com/docs/en/build-with-claude/thinking/turn-off). Anthropic's [model page](https://platform.claude.com/docs/en/models/overview) lists it for tasks such as extraction, [its ID is a pinned version](https://platform.claude.com/docs/en/about-claude/models/model-ids-and-versions), and [its retirement](https://platform.claude.com/docs/en/about-claude/model-deprecations) is not before October 7, 2027.

**What a request costs the user.** At requests this size, `claude-haiku-5-5` and `gpt-6-luna` both cost $0.10 per million input tokens and $0.50 per million output tokens. A rules suggestion is roughly 1,500 tokens in and 200 out by the maintainer's estimate, so about $0.00025. Either account may need prepaid credit first.

**Step 3's models,** confirmed when each entry is built: `kimi-k3.2-flash`, which always thinks; `deepseek-flash` with thinking off; `openai/gpt-oss-20b` on Groq at `low`; and one each for Mistral and OpenRouter, chosen then because their pages read for this design name no clear small default. **Built with** `mistral-small-2603`, a dated version whose thinking can be off, and `openai/gpt-oss-20b` on OpenRouter, an open model that many of its companies run.

**Step 5's models:** `grok-4.3`, the only Grok model that can answer without thinking; `zai-org/GLM-5.2` on Together AI with thinking off; `deepseek-v4p1-flash` on Fireworks AI, asked for little thinking; `gpt-oss-120b` on Cerebras at `low`; and `glm-5.3-flash` on Z.ai at `low`, the least it takes.

**Where step 5's providers differ,** each in code beside the entry: the schema also goes in the instructions for Together AI and Fireworks AI, and only there for Z.ai; Fireworks AI gets no `strict`; Cerebras, Fireworks AI and Grok get "a number or null" written as `anyOf`; Together AI may end a finished answer with `eos`; and Grok answers 400 for a wrong key. The checks on an answer's fields are the same for all.

**Chat Completions.** `POST` to the entry's address with the instruction, one user message, `response_format: json_schema`, and the entry's own fields for the token limit and for thinking. An answer counts only with one choice, `finish_reason: "stop"`, role `assistant`, text content and no tool call. A separate reasoning field is ignored and never logged.

**The key check per entry** uses an address that needs the key. OpenRouter's is [`GET /api/v1/key`](https://openrouter.ai/docs/api/api-reference/api-keys/get-current-api-key.md). Only the status is read. A key for a custom server, or for Z.ai, whose pages document no such address, is saved unchecked.

**A provider that needs no key.** `aiProviders` gains `needsKey`, `checksKey`, `tried`, `model` and the data notice. For `KEY=none`, a request carries no key, and one that does is refused. The AI limits per user and per server still apply.

### 8. What this amends

| Rule today | Amendment |
| --- | --- |
| ADR-0019: registered adapters, each with an exact address, and a separate design for any custom one | More entries of the same kind. §4 is that design for servers the operator adds |
| ADR-0010: 512 output tokens and 15 seconds in all. ADR-0040, question 4: "a lighter model is the fix, not a higher limit" | 2,048 tokens for models that always think or that Keynest doesn't know (Gemini's known models keep 512, §7), because some providers no longer have one that doesn't. 60 seconds for custom servers, one request at a time |
| ADR-0010: every request needs a key | Not for a custom server set to `KEY=none` |
| ADR-0010: no agent "invents a credential" for provider evidence | A made-up key may be sent once per provider to see how it refuses one, as was done for Google. It is never evidence that the provider works |
| ADR-0039 §7: one more attempt after 502 or 503 | Also after Anthropic's 529, and never when the provider says not to |
| ADR-0038 step 2: one custom destination, so that "no prompt leaves their network" | Up to five, private or public. The promise holds only for a private one that doesn't pass text on, and the page says which it is |
| ADR-0038 step 2: a key for a custom server is given per request | It may also be saved, under ADR-0041's rules |
| ADR-0040: a provider is on when its model is set | Still true for OpenAI and Gemini. Others use `KEYNEST_AI_PROVIDERS` |
| ADR-0041 §4: two key-check addresses | One per entry. None for custom servers and Z.ai, whose keys are saved unchecked |
| The success test page: used texts are kept only as development cases | Run 3's 20 texts may be used once per provider and model while the shared instructions and fields stay the same (§6) |

### 9. Trying it

- **On the test site:** hosted providers work there once the operator turns them on. A model on a computer at home doesn't, because that site's API runs in Render's cloud and can't reach a home network. A hosted model server with `https` and a key does.
- **At home:** a Compose file added in step 4 runs Keynest with Ollama beside it on a private network. On Docker Desktop, a model server already running on the computer is reached at [`host.docker.internal`](https://docs.docker.com/desktop/features/networking/networking-how-tos/). **[needs verification]** on Windows, where Ollama [listens only on the computer itself](https://docs.ollama.com/faq.md) by default.
- **Measured on January 1, 2027, in CI:** `qwen2.5:1.5b` got 2 and then 3 of run 3's 20 texts right, and `qwen2.5:7b` got 4, where Gemini got 16. The requests, the limits and the checks worked; the models misread the texts. So the Compose file leaves the rules suggestion off, and the guide gives the scores.

## Build order

Each step is its own PR with a review and the owner's yes.

| Step | What | What changes for security |
| --- | --- | --- |
| 1 | OpenAI repaired, the list with its setting, the tried label and data notices, for OpenAI and Gemini | No new destination. The OpenAI answer reader accepts two more kinds of item, unread. A limit of 2,048 tokens for OpenAI and Gemini models Keynest doesn't know |
| 2 | Anthropic, and `x-should-retry: false` for every provider | One new address. One more retried status |
| 3 | The shared Chat adapter with Kimi, Mistral, Groq and OpenRouter, and DeepSeek on the Responses adapter | Five new addresses, three of whose companies say they may train on text unless the user opts out. A higher token limit for models that always think |
| 4 | Custom servers, the Compose file and the test with a real small model | **The largest change:** the first address not fixed in code, the first plain `http` and the first request without a key |
| 5 | Grok, Together AI, Fireworks AI, Cerebras and Z.ai, in one PR | Five new addresses. Z.ai's answers aren't held to a schema by Z.ai, and a key for it is saved unchecked |

Guides and the threat model change with each step. Turning a step's setting off undoes it, and no step needs a database migration.

## Choices the owner made (D42), with the maintainer's suggestions

The owner accepted all three suggestions.

1. **May Keynest offer providers nobody has tried with a real key?** Suggestion: yes, with the label in §6, and only when the operator names them. The other way is to hold each one back until someone runs the test, which could leave most of the list unavailable for a long time.
2. **Which providers first?** Suggestion: OpenAI, Anthropic, then Kimi, DeepSeek, Mistral, Groq and OpenRouter together, then your own servers. Kimi, DeepSeek and Mistral say they may train on what is sent unless the user opts out, and Mistral's free plan may too. The page tells the user before they choose.
3. **Accept the design, built in the steps above?** Suggestion: yes.

## What risk is left

- **Documentation isn't proof.** Untried adapters may fail at first use. The strict reader makes that an error, not a wrong change.
- **Terms change.** A data notice is true on its date. The guide has the maintainer check them again with each release that changes the list.
- **More companies can receive the pasted text,** each under its own terms. A browser check already refuses text that holds the form's password or username.
- **Models retire.** Each entry needs upkeep, and a retired model answers "unavailable" until an update or the operator's own model setting.
- **A server without a key can be used by any signed-in session,** a stolen one included, up to the AI limits. It costs the operator computing time, not money or secrets. A key can't be saved for such a server.
- **An operator can choose badly:** a server that passes text on, or a shared network with plain `http`. Keynest checks the address, not the server's behavior.

**Threat model, when built:** T16 gains the new destinations and the untried state. T29 gains custom servers' keys. A new row covers a custom destination that points, or is made to point, at the wrong system. The owner rates it with step 4.

## Tests

- **Every entry:** the exact address, headers and body, the documented answers, no redirect or proxy, the key only in its header, and successive keys never mixing.
- **Zero calls** when AI is off, a provider isn't offered, a key is missing, or a key is given where none is needed.
- **Destination binding:** each refused kind of address, IPv4 and IPv6, a name with one good and one bad address, a name whose answer changes between two requests and between the check and the connection, a wrong certificate, `http` on a public address, a bad path or a user name in the setting, and a saved key after the address changed.
- **Custom servers:** a slow server, one that ignores the schema, an oversized answer, two requests at once, and other providers working meanwhile.
- **Logs:** the T11 canary runs each adapter and checks that no custom address, text or key is logged.
- **Manager Web:** no provider chosen in advance, the notice for every entry, the label, a provider without a key, and keyboard use.

## Alternatives refused

- **Letting users type an address** (§2).
- **One gateway only, such as OpenRouter.** It is the least code, but every user would need an account there and trust one more company.
- **Each company's own software library.** They bring dependencies, their own retries and redirects, and would bypass the shared transport.
- **Anthropic through an OpenAI-shaped address.** Its own API documents the schema, stop reasons and errors this design relies on.
- **Repairing answers from servers without schema support.** Guessing what a model meant is what the strict reader exists to prevent.

## References

- [ADR-0010](ADR-0010-ephemeral-byok-policy-explanation.md), [ADR-0019](ADR-0019-ai-egress-boundaries.md), [ADR-0038](ADR-0038-ai-plan.md), [ADR-0039](ADR-0039-policy-help.md), [ADR-0040](ADR-0040-gemini-provider.md), [ADR-0041](ADR-0041-saved-ai-keys.md), [success test](../../design/ai/policy-help-success-test.md).
- [OWASP on server-side request forgery](https://cheatsheetseries.owasp.org/cheatsheets/Server_Side_Request_Forgery_Prevention_Cheat_Sheet.html): match a list, build the request yourself, follow no redirects, connect to the checked address.
- Provider pages are linked where they are used. Also read for the later entries: [xAI](https://docs.grok.com/developers/model-capabilities/text/structured-outputs.md), [Together](https://docs.together.ai/docs/inference/chat/structured-outputs.md), [Fireworks](https://docs.fireworks.ai/structured-responses/structured-response-formatting.md), [Cerebras](https://inference-docs.cerebras.ai/capabilities/structured-outputs.md), [Z.ai](https://docs.z.ai/guides/capabilities/struct-output.md), [Alibaba](https://www.alibabacloud.com/help/en/model-studio/qwen-structured-output).
