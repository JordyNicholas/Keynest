# Policy help: impact preview and rules suggested from a site's text

The Manager API and Manager Web implement [ADR-0039](../architecture/decisions/ADR-0039-policy-help.md). There are two routes:

- **The impact preview** uses no AI and is always available to a signed-in owner.
- **The rules suggestion** sends text the owner pastes to an AI provider with the owner's own key. It is off unless the operator turns on two switches.

## Manager Web

- **Check impact.** In **Account settings → Password policy**, **Check impact** sits next to **Save**. It counts how many of your items the rules in the form would fail, compared with today, and why, for example: "14 of your 120 checked items wouldn’t meet these rules, 3 more than today (9 too short, 6 missing a number)." It never saves.
- **Check impact counts as a reveal.** In a browser session each check counts like revealing a password. After 10 checks or reveals in five minutes, by default, Keynest asks for your password again, the same way it does for reveals.
- **Paste the website’s rules.** When the operator has turned the suggestion on, this is the first step in an item's **This website’s own password rules** section. You paste the rules as the website shows them, choose the AI provider when the server offers more than one, and enter your key for it. A key typed before you switch provider is cleared. The page says what leaves Keynest before you press **Suggest rules**, and refuses text that contains a password or username of 4 characters or more typed in the form. It also shows [what the chosen provider does with the text](policy-explanations.md#providers-and-their-data-notices) and whether Keynest has tried it with a real key, so paste only the site's public rules.
- **What a suggestion does.** It fills the **Password Rules text** field and shows, in the second step, **Check the rules, then use them**, worked out by Keynest:
  - what the rules mean;
  - what is weaker than your account rules;
  - what the Password Rules language can't say;
  - a warning when the rules allow fewer than 8 characters.

  Nothing applies until you choose **Use these rules for this item** and save the form. See the [Vault guide](../manager/vault.md#add-edit-rotate-or-delete).

## Impact preview

`POST /api/v1/account/password-policy/preview` takes the same body as `PUT /api/v1/account/password-policy`, including `siteRules`, and saves nothing. A body that saving would refuse gets the same `400`. The answer is `no-store` and holds counts only:

```json
{"checkedCount": 120, "failingNowCount": 11, "wouldFailCount": 14,
 "byReason": {"password.require_digit": 6, "password.too_short": 9},
 "notAffectedCount": 31, "uncheckedCount": 0}
```

- **`failingNowCount` and `wouldFailCount`** count items that fail the saved rules and the draft. `byReason` counts the draft's failures by violation code, so one item can count under several codes.
- **How each item is checked:** the rules are worked out again under the draft, the way they would be after saving, including websites' own rules and an item's own rules. Turning site rules off moves those items onto the account rules, and turns an item's own rules off as well.
- **`notAffectedCount`** counts items whose rules come out the same under the draft, plus authenticator keys, recovery codes and API tokens. A draft that changes only the expiry window affects no item.
- **`uncheckedCount`** counts items Keynest couldn't open, as in the [health report](vault-health.md).
- **Never in the answer:** item IDs, labels or lengths.
- **The reveal budget.** In a browser session each preview counts as one reveal toward the reveal budget ([ADR-0033](../architecture/decisions/ADR-0033-open-security-risks.md) §2). When the budget is spent the answer is `403 {"error":"reveal_unlock_required"}`, and `/browser/unlock` restores it, as for reveals. A `400` costs nothing. Bearer sessions are not counted.
- **Limits.** The preview shares the health report's limit: one check at a time per owner and two per instance. A second answers `429 {"code":"VAULT_HEALTH_BUSY"}` with `Retry-After: 5`. The route is also in the API's per-address rate limit.
- **Events.** Each preview records `ACCOUNT_POLICY_PREVIEW` with the outcome only, and appears in Recent activity.

## Rules suggestion

`POST /api/v1/ai/rules/suggest` takes these two fields, and `"savedKey": true` when a browser session uses the owner's [saved key](saved-ai-keys.md#using-a-saved-key):

```json
{"providerId": "openai", "text": "Use 10 to 20 lowercase letters and numbers, with at least one number."}
```

`providerId` is one of [these IDs](policy-explanations.md#contract) ([ADR-0042](../architecture/decisions/ADR-0042-any-ai-provider.md)), and must be one the server offers; any other answers `400 AI_PROVIDER_UNSUPPORTED` before admission, with no call.

Otherwise the provider key goes in `X-Keynest-AI-Key`, as for the [explanation](policy-explanations.md).

- **What the text may hold.** 1 to 2,048 characters, not blank, with no control characters other than tab and new lines, no Unicode line or paragraph separators, and no `KEYNEST_DATA` marker. A body is at most 8 KiB. Extra fields or a second key header are refused before any provider call.
- **What the provider receives.** A fixed instruction, which describes a few plain fields to fill in from the text, what to leave out and three worked examples of its own, then the text inside a delimited data block, with a strict schema of those fields ([ADR-0039 §7](../architecture/decisions/ADR-0039-policy-help.md#7-the-second-try-d40-december-28-2026)). Nothing else: no item, account or Vault data. The OpenAI adapter sends `store:false`, no tools and the [output-token limit](policy-explanations.md#configuration-and-limits) for its model. `store:false` doesn't mean OpenAI keeps nothing; its own retention terms still apply. The Gemini adapter sends the same instruction, text block and schema to `generateContent`, with no tools and its own output-token limit; on Gemini's free tier Google may use and review what is sent (see [the explanation guide](policy-explanations.md#provider-references-checked-for-implementation)). The Anthropic adapter sends the same three to its Messages API, with no tools and its own output-token limit. So do the [providers that share an adapter](policy-explanations.md#the-providers-that-share-an-adapter).
- **What comes back.** Only these fields, every one required and no others: `rules_found`; `min_length` and `max_length`; `uppercase`, `lowercase`, `digit` and `symbol`, each `required`, `allowed` or `not_allowed`; `letter_of_either_case_required` and `digit_or_symbol_required`; `symbols_allowed` (`any`, `only_listed` or `any_except_listed`) with `symbols_list`; `required_symbols_list`; `spaces` (`allowed`, `not_allowed` or `not_mentioned`); and `max_consecutive`. A list is at most 200 characters. Anything else, or the key anywhere in the answer, is `502 AI_INVALID_OUTPUT`. Keynest writes the Password Rules from the fields itself, keeping only ASCII punctuation from a list, so nothing the provider wrote reaches the rules.
- **What Keynest checks before answering.** A suggestion is kept only if all of these hold:
  - the [Password Rules parser](vault-site-rules.md) reads it with no notes;
  - writing it back gives the same rules on a second parse;
  - the converted policy passes the policy-file schema.

  Anything else is dropped.
- **The answer.** `{"found": false, "reason": "..."}` when no rules came back or they failed a check. `reason` is one fixed value, so the page can say which:
  - `NO_RULES`: the provider answered that the text has no password rules, or filled in no rule at all;
  - `UNREADABLE`: the provider's fields contradict each other, such as a shortest length above the longest, or give rules the parser doesn't read cleanly, so Keynest set them aside;
  - `NOT_USABLE`: Keynest read the rules but couldn't convert them into a policy an item can use.

  Otherwise `{"found": true, "rules": "...", "converted": {...}}`:
  - `rules` is Keynest's own written string, never the model's.
  - `converted` has the same shape as [`/account/password-policy/convert`](account-password-policy.md#http-contract), applied with the account's rules, as typed site rules are. Its `notKept` and `accountProblems` say what is weaker than the account rules.
  - The answer is `no-store`. The model's text is never returned, logged or stored.
- **When it is off.** The route answers `503 {"error":"AI_DISABLED"}` without a provider call unless both `KEYNEST_AI_ENABLED=true` and `KEYNEST_AI_RULES_SUGGEST_ENABLED=true` are set.
- **Other errors and limits.** Errors use the explanation's fixed codes. `429 AI_RATE_LIMITED` can also mean that the key's quota with the provider is used up; a free-tier Gemini key reaches it quickly. The route shares the explanation's admission: two calls at a time, five a minute per owner and twenty a minute per instance. It is also in the API's per-address rate limit.
- **Events.** Each request records `AI_RULES_SUGGEST` with its outcome and a fixed `result`: `FOUND`, the `reason` above, or the error code ([security events](../security/events.md)). When the provider was called, it also records `provider_status`, the provider's HTTP status or `0` when no complete answer came back, and `attempts`. Never the text, the rules or the key.
- **One more attempt.** When the provider answers 502, 503 or 529 (Anthropic's "temporarily overloaded"), or the connection can't be made, Keynest tries once more after a second, if at least five seconds of the 15-second limit are left. A slow or lost answer, a `500` or `504`, a quota (`429`) or a refused key is never sent again, because the provider may have run it. Nor is an answer with the header `x-should-retry: false`, which says that trying again won't help. Keynest doesn't read `retry-after`: it waits one second. The same applies to explanations.
- **Whether Manager Web offers it.** `GET` and `PUT /api/v1/account/password-policy` answer `aiRulesSuggest: true` when both switches are on and at least one provider is set up, and `false` otherwise. `aiProviders` lists the providers offered, OpenAI first, and is left out when none is. Each has `id`, `name`, `model`, `tried` (whether that provider and model passed the success test), `needsKey` (whether a request must carry a key), `checksKey` (whether Keynest [checks a key](saved-ai-keys.md) before saving it) and `notice` (`company`, `training`, `keeps`, `place`, `terms`, `checkedOn`), the [data notice](policy-explanations.md#providers-and-their-data-notices) as text. A [server the operator added](../operators/ai-own-server.md) has `ownServer`, `private` or `public`, instead of a notice, comes after the others, and never shows its address.

## Read a website's error

`POST /api/v1/ai/rules/read-error` reads the error that a website showed when it refused a password, to fill in the form of [Fix the rules](vault-site-rules.md#correct-an-items-own-rules) ([ADR-0046 §4](../architecture/decisions/ADR-0046-fix-refused-rules.md#4-what-is-sent-and-the-amendment-to-adr-0010-and-adr-0019)). It takes the same two fields as a rules suggestion, and `"savedKey": true` in the same way:

```json
{"providerId": "gemini", "text": "Your password can't be longer than 18 characters."}
```

Everything above about the provider, the key, the block the text goes in, the schema, one more attempt, limits and errors holds here too. The differences:

- **What the text may hold.** At most 1,000 characters, and no email address or link. An email address has a letter or digit before the `@` and a site name after it. A link has a scheme or `www.`, or is a site name or an IP address with a path. A plain site name such as `acme.com` may stay. A text with either answers `400 AI_INVALID_REQUEST` and reaches no provider. Manager Web checks the same, and also refuses text that holds the password or username in the form, which only the browser can check.
- **Only the error.** The request has no field for the item, its rules or its password. One with any other field is refused.
- **Its own instruction.** It says that an error is a complaint, often about one rule, and that what it says about the refused password isn't a rule. The rules suggestion's instruction is unchanged.
- **The answer.** `{"found": true, "stated": {...}, "rules": "..."}`. `stated` holds the fields under the names that [the correction](vault-site-rules.md#correct-an-items-own-rules) takes, so it can go there as it is. Its symbol lists hold only ASCII punctuation, each character once, so no word of the model's gets through. `rules` is the same as Password Rules, written by Keynest and without the item's or the account's rules. Otherwise `{"found": false, "reason": "..."}`, with `NO_RULES` or `UNREADABLE` as above.
- **Nothing applies.** The answer fills in a form. The corrected rules are another request without AI, and the owner chooses whether to use them.
- **When it is off.** `503 AI_DISABLED` unless both `KEYNEST_AI_ENABLED=true` and `KEYNEST_AI_RULES_ERROR_ENABLED=true` are set. `aiRulesError` in the account rules answer says whether it is offered.
- **Events.** `AI_RULES_ERROR_READ` with `FOUND`, `NO_RULES`, `UNREADABLE` or the error code, `provider_status` and `attempts`. Never the error, the fields or the key.

Nobody has tested it with a real provider yet. The [fix-rules success test](../design/ai/fix-rules-success-test.md) has 20 errors and a bar of 16.

## Configuration

| Setting | Default | Meaning |
| --- | --- | --- |
| `KEYNEST_AI_RULES_SUGGEST_ENABLED` (`keynest.ai.rules-suggest-enabled`) | `false` | Offer rules suggested from pasted text. Needs `KEYNEST_AI_ENABLED=true` too, so turning on the explanation alone sends nothing new |
| `KEYNEST_AI_RULES_ERROR_ENABLED` (`keynest.ai.rules-error-enabled`) | `false` | Offer reading a website's pasted error. Needs `KEYNEST_AI_ENABLED=true` too |
| `KEYNEST_AI_PROVIDERS` (`keynest.ai.providers`) | none | The reviewed providers to offer, shared with the explanation ([settings](policy-explanations.md#configuration-and-limits)) |
| `KEYNEST_AI_OPENAI_MODEL` | none | Another OpenAI model than the reviewed one, shared with the explanation; also turns OpenAI on |
| `KEYNEST_AI_GEMINI_MODEL` (`keynest.ai.gemini-model`) | none | Another pinned Gemini model than the reviewed one, shared with the explanation; also turns Gemini on ([ADR-0040](../architecture/decisions/ADR-0040-gemini-provider.md)) |
| `KEYNEST_AI_ANTHROPIC_MODEL` | none | Another Anthropic model than the reviewed one, shared with the explanation; doesn't turn Anthropic on by itself |
| `KEYNEST_AI_MISTRAL_MODEL`, `KEYNEST_AI_GROQ_MODEL`, `KEYNEST_AI_OPENROUTER_MODEL`, `KEYNEST_AI_KIMI_MODEL`, `KEYNEST_AI_DEEPSEEK_MODEL`, `KEYNEST_AI_XAI_MODEL`, `KEYNEST_AI_TOGETHER_MODEL`, `KEYNEST_AI_FIREWORKS_MODEL`, `KEYNEST_AI_CEREBRAS_MODEL`, `KEYNEST_AI_ZAI_MODEL` | none | The same for these providers. `xai` is Grok |

The local Compose files don't forward AI settings. Rollback needs no migration: turn the switch off, or go back to a release without the routes.

## Whether it helps

ADR-0039 §4 asks for a recorded test before the suggestion is described as useful: 20 real rule texts, at least 16 matching rules written by hand, and faster than typing. The test needs a dedicated provider key and a cost decision from the owner, and can use any provider offered. Its method and results are in the [policy help success test](../design/ai/policy-help-success-test.md). Run 3, on December 31, 2026, matched 16 of 20 with Gemini, the bar exactly; speed wasn't measured. Typing the rules stays the main way, and the suggestion stays off by default.
