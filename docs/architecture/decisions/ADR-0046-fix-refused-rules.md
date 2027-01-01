# ADR 0046 — Fix refused rules: correct a website's rules from its own error

## Status

**Proposed** — January 1, 2027 (America/Sao_Paulo). It authorizes no implementation. It is feature 2 of [the ranked AI features](../../design/ai/next-features.md#2-fix-refused-rules). On January 1 the owner asked for this design to start ("Start both"); accepting it, and merging each build step, need the owner's yes.

If accepted, it amends [ADR-0010](ADR-0010-ephemeral-byok-policy-explanation.md) and [ADR-0019](ADR-0019-ai-egress-boundaries.md) for exactly one new kind of AI input, described in §4, once step 2 is built. There is no database migration.

**The owner's requirement, January 1, 2027:** "We will use the Gemini API Key to test all AI features implemented, but they should work regardless of which provider is defined."

## Context

Keynest makes a password, the website refuses it, and the website says why: "Password must not be longer than 18 characters." That sentence is the best description there is of a rule that the site's page never mentioned. Today the owner has to turn it into Password Rules text by hand, such as `maxlength: 18;`, and merge it into whatever rules the item already has.

What exists, checked in the code at `2a7dd46`:

- **An item's own rules** ([ADR-0032](ADR-0032-browser-companion.md) §4): a Password Rules string for one website login. They apply only when the address is `https`, the site isn't on the shared list and **Use websites' own rules** is on. They change only together with a new password.
- **The rules suggestion** ([ADR-0039](ADR-0039-policy-help.md) §2 and §7): the owner pastes a site's rule text, the provider fills 14 fixed fields, Keynest writes the rules from them and two parsers check them. **It starts from nothing each time:** it replaces the item's rules and can't add one rule to them.
- **Account rules are laid under an item's rules** when they are used (`PasswordRules.toPolicy`), so an item without rules of its own isn't without rules.
- **Any provider** ([ADR-0042](ADR-0042-any-ai-provider.md)): every adapter sends a fixed instruction, one text in a data block and a schema.

**What errors look like.** Three things stand out in the real ones found for this design:

1. **Many name one rule, in few words.** Keycloak, which many sites use for sign-in, has 16 messages for a refused password ([a copy of its English texts](https://gitea-s2i2s.isti.cnr.it/S2i2S-OpenCustomization/s2i2s-theme/raw/commit/2ab26780600d44ee29ef8eaa0d947a05f1c4333f/login/messages/messages_en.properties)), such as "Invalid password: maximum length {0}." Six of them name a rule that Password Rules can say.
2. **Some name several at once:** "Please enter a password containing both numbers and letters that is 6-12 characters long. Please use English characters only." ([a report about next.co.uk](https://bugzilla.mozilla.org/show_bug.cgi?id=1692184)).
3. **Some name nothing useful:** "[Invalid characters in password](https://bugs.launchpad.net/canonical-identity-provider/+bug/1847064)", or that the password is too common or was used before. No model can find a rule that isn't there.

This is a handful of examples, not a survey. They still settle the shape of the feature: reading the error is often the easy part. Adding its rule to the ones in use, without losing or loosening any, is the part that the owner can't easily do by hand.

## Decision

### 1. Two parts, and the useful one needs no AI

**Correcting the rules** uses no AI and is always there. The owner says what the website complained about in a small form, and Keynest adds it to the item's rules and shows what changed.

**Reading the error** is optional. An AI provider fills in that form from the pasted error. It is off until the operator turns on both `KEYNEST_AI_ENABLED` and a new switch, `KEYNEST_AI_RULES_ERROR_ENABLED` (default `false`), so an upgrade sends nothing new.

This is the breach helper's pattern ([ADR-0045](ADR-0045-breach-helper.md) §1). With AI off, or with a provider that does badly, the owner loses the filling in and nothing else.

### 2. What the owner sees

On the add form and on **Rotate password**, under the new password: **Did the website refuse it?** It opens the section **This website's own password rules** at a new part, **Fix the rules**.

1. **Paste the website's error** (only with AI on), choose the provider and press **Read the error**. This fills the form below and goes straight on to step 3.
2. **What did the website say?** The form: at least and at most how many characters; must include a lowercase letter, an uppercase letter, a letter, a number, a symbol, or a number or symbol; doesn't accept lowercase, uppercase, numbers, symbols or spaces; the symbols it refuses, or the only ones it accepts; the most times one character may repeat.
3. **The corrected rules,** in plain words, as changes: "Maximum length: 128 → 18". Then **Use these rules for this item**, the same button as today. Nothing applies before it, and nothing is saved before the owner saves the form with a new password.

With **Generate on save** on the add form, the item is already saved when the website refuses its password, so that correction happens on **Rotate password**.

Keynest then makes the next password with the corrected rules. If the website refuses that one too, the owner does the same again, and the rules build up.

**A check that needs no AI and sends nothing.** If the refused password is still in the form's field, the page tests it against the corrected rules, in the browser. If it still fits them, the correction can't be the whole reason, and the page says: "The password the website refused still fits these rules. Check the error again: something may be missing." This catches a rule that the owner or the model missed. On **Rotate** the saved password isn't on the page, so a refused password that was already saved can't be tested.

**When Keynest can't correct the rules,** it says why and what to do instead:

| Case | What the page says |
| --- | --- |
| The site is on the shared list | Its listed rules win, as today. The generator's own options can still make a shorter or simpler password within them |
| Websites' own rules are off, or the address isn't `https` | The existing messages for an item's own rules |
| The error gives no usable rule ("too long", "already used", "too common") | It names no rule Keynest can set. Look for the rules on the site's page, or set a length below the refused one, or just make another password |
| The rules already say all of it | They already say this, so the website may have another rule |
| No password can meet the result | Nothing changes, and the form stays open |

### 3. How a correction is added

`POST /api/v1/vault/item-rules/correct` takes the rules in use and the form's fields, and answers the corrected rules, the changes and the same conversion as the rules suggestion. It calls no provider, stores nothing, is `no-store` and has the session, CSRF and rate-limit checks of the site rules lookup beside it. A new class in `libs/keynest-policy` does the work on parsed rules, not on text.

**Where it starts:** the item's own rules as the form has them, or no rules at all. Account rules aren't copied in, because they are laid under the result anyway. With neither, "at most 18 characters" alone gives `allowed: ascii-printable; maxlength: 18;`, and the account's minimum of 16 still applies.

**The principle: a refusal means the rules were too loose.** They allowed a password that the website doesn't. So a correction only narrows them:

- the longer of two minimums, the shorter of two maximums and the lower repeat limit;
- only the characters that both allow;
- every required kind from both.

**Where the two can't both be true, the website's error wins,** because it is newer and comes from the check itself. Keynest drops the old rule and lists it among the changes:

- a minimum above the maximum keeps only the lengths the error names;
- two lists of symbols with none in common keep the error's list;
- a symbol the error requires becomes allowed;
- an old required kind that no allowed character can meet any more goes, also when only a space is left of it.

One trap is settled here so that the build doesn't fall into it: `PasswordRules` adds every required character to the allowed ones. So a forbidden `#` must be taken out of the required symbols first, or it comes back.

The result goes through the two parsers of ADR-0039 §2: Password Rules, written and read back to the same rules with no notes, and the policy schema.

**Tried in a prototype,** outside the repository, with the real parser and writer: 200,000 random pairs of rules. Every corrected set stayed within the error's rules, and within the old ones too whenever nothing had to be dropped. All of them read back the same. 337 pairs had no possible result and were refused. The prototype doesn't prove the final code; the same property becomes a test.

**What the fields can't say,** and so is left out: "at least 2 numbers", "three of these four kinds", names, words and earlier passwords. Password Rules can't say them either. The page lists this beside the form.

**Narrower isn't always stronger.** "At most 8 characters" makes a weaker password, whether the website really said it or not. The page shows, as today, what is weaker than the account rules, warns below 8 characters, and Keynest doesn't make passwords shorter than that.

### 4. What is sent, and the amendment to ADR-0010 and ADR-0019

`POST /api/v1/ai/rules/read-error` takes `providerId`, `text` and the key, or `savedKey`.

| | Reading a website's error |
| --- | --- |
| Input to the provider | A fixed instruction, then the pasted error in a delimited data block. Nothing else. **The request has no field for the rules in use, the item or the password,** so no adapter can send them by mistake |
| What it reveals | The error as pasted. It can name the site, and sometimes quotes a character of the refused password |
| Output schema | The 14 fixed fields of ADR-0039 §7, unchanged. Every field required, no others |
| What reaches the page | Yes or no answers, numbers and ASCII punctuation, in Keynest's own words. No word the model wrote |
| Authority | None. The answer fills a form; the owner decides to use the rules and saves |
| Bounds | 1,000 characters, where the rules suggestion takes 2,048: an error is short, and a low limit stops a whole page from being pasted by accident. Inbound body 8 KiB. The same key handling, timeouts, output limits, one more attempt and admission as the other AI routes, shared with them |
| Events and logs | A fixed `AI_RULES_ERROR_READ` event with `FOUND`, `NO_RULES`, `UNREADABLE` or the error code. The text, the fields and the key are never logged or stored |

**What is refused before sending.** The browser refuses text that holds the form's password or username of 4 characters or more, as today. New here: the browser and the server both refuse text with an email address or a link, and the page says what to take out. A website's error is shown to someone who is signed in or signing up, so it is likelier than a page of rules to address them. Refusing is enough here, because an error rarely holds one. The breach helper cleans its text because nearly every breach email does.

**What can still go out.** A person's name, or the item's *saved* password on **Rotate**, which isn't on the page to compare with. No site seen for this design prints a password in an error. The page shows the text before it goes and asks for the error only.

**Its own instruction.** The rules suggestion's instruction stays word for word as it is, because its test result depends on it. Errors need other examples: what the site says about the refused password ("yours has 24 characters") isn't a rule, and "can't be longer than 18" and "contains characters that aren't allowed: # %" are. The text stays data, never instructions, and safety rests on the fields and the parsers, not on the prompt.

### 5. Any provider

Each adapter gets one more method that sends this instruction and text with the schema it already sends. That covers every kind in ADR-0042: Gemini, OpenAI, Anthropic, the providers that share an adapter (step 5's included, once built) and the operator's own servers, with or without a key. **No new destination, no provider-specific wording and no new limit.** The page keeps the provider's data notice and the "not tried yet" label.

**When a provider or a small model does badly:**

| What happens | Result |
| --- | --- |
| No answer, a refusal, a cut-off answer or one that isn't the schema | A message with the reason. The form stays, ready to fill in by hand |
| Fields that contradict each other | The same: `UNREADABLE`, nothing filled in |
| A wrong but well-formed answer | The owner sees it in the form beside the error, and as changes before using it. The refused password is tested against it. At worst, the website refuses another password or the password is weaker than it needed to be, for that one item |
| A provider and model that ran the success test (§6) and missed the bar | Keynest stops offering that pair for this feature, in code, as ADR-0042 §6 does for the rules suggestion. Its other uses stay |

**Small models on a computer at home probably aren't good enough.** On the rules suggestion, `qwen2.5:1.5b` got 2 and 3 of 20 and `qwen2.5:7b` got 4, where Gemini got 16. Errors are shorter, so they may do better; nobody has tried. So the Compose file for a model of your own leaves this switch off, and the guide gives those numbers and says to run the test first.

Until a pair passes, the page says: "Nobody has tested reading website errors with this provider and model yet."

### 6. The success test

It asks whether reading errors with AI is good enough to turn on. The form doesn't depend on it.

- **Twenty errors,** at least twelve of them copied from real websites or from software that many websites use, each with its source. At least four in Portuguese, Spanish or another language; at least three with no usable rule; at least five with several rules; at least four that list symbols.
- **Each has the rules in use before it and the corrected rules expected after it,** checked by a second reader who sees only the errors. Other sensible readings are listed before the run.
- **The errors and the answers are merged before the instruction is written.** Run 3 of the rules suggestion couldn't say that. Other errors, kept apart, are for developing.
- **With the owner's Gemini key,** on the free tier, through the existing script, which gains a mode for errors. About five minutes, at no cost. The first complete run counts.

**The bar, a suggestion for the owner to change before the run: at least 16 of 20 right, and none that sets a maximum length below the website's or bans a kind of character that the website accepts.** Those two are the mistakes that make a password weaker without anyone noticing. Below the bar, the AI part stays off and the form stays.

A pass counts for that provider and model only. The same twenty may be used once for each other pair while the instruction and the fields stay the same.

### 7. Tests

- **Adding a correction:** each case of §3, and the property from the prototype over random rules: inside the error's rules always, inside the old ones unless a dropped rule is listed, and read back the same.
- **The correct route:** rules it can't read, rules longer than the limit, an impossible result, another owner's account rules never used, no provider call, H2 and PostgreSQL.
- **The AI route:** either switch off, anonymous, a wrong body, an email address, a link, too long, over the limits: a fixed error and zero provider calls. Made-up answers with other fields, free text, contradictions, instructions followed and the key.
- **Every adapter** against its local stand-in, with the exact text and instruction checked, and a test with distinct rules, label, address and username in the item that none of them is in the request.
- **Logs:** the T11 canary gains a pasted error and a refused answer.
- **Manager Web:** the form without AI, filled by AI and then changed by hand, a late answer after the owner went on, the refused password tested in the browser only, each message of §2, keyboard use and the phone width.

## Build order

Each step is its own PR with a review and the owner's yes.

| Step | What | What changes for security |
| --- | --- | --- |
| 1 | **The form, without AI:** the correct route, **Fix the rules** on both forms, the check of the refused password, and the guide | No new data leaves. One route that computes on rules the owner sends |
| 2 | **Reading the error,** for every provider, off by default: first the test's errors and expected answers in their own small PR, then the route, the switch, the page, the script and the guides | One more pasted text can go to the provider the owner picks |
| 3 | **The success test** with the owner's Gemini key, recorded | None. Turning it on at the test site is the owner's word |

Step 1 is useful by itself to everyone, and is most of the work. If step 2 disappoints, nothing else is lost. Going back a release needs no step: the routes and the switch disappear, and rules already saved are ordinary item rules.

## What risk is left

- **One more text can leave the server.** An error can hold something that Keynest doesn't recognize, such as a name. On Gemini's free tier, Google may use it and people may review it, as the page says.
- **A hostile website can lie in its error** to get a weaker password. That password is for the same website, which receives it anyway, and the page shows what is weaker.
- **A wrong reading that looks right.** The checks catch contradictions and a missed rule, not every mistake. The owner is the last check.
- **A wrong maximum stays.** Corrections only narrow, so a mistake isn't undone by the next one unless the two contradict. **Change the rules** and **Stop using these rules** are still there.
- **Listed sites aren't helped.** See below.

**Threat model, when built.** No new row. **T26** (weaker passwords through websites' rules) gains the correction with step 1: what is weaker is shown, and the floor of 8 holds. **T16** (AI features) gains the pasted error with step 2. **T11** gains the log canary's new cases, and **T32** (servers of the operator's own) one more text that they may see. The maintainer suggests leaving all four ratings as they are.

## Alternatives refused

- **Sending the rules in use to the model,** so that it answers the corrected rules. Simplest to build. They are saved with the item, and ADR-0039 lets nothing from the Vault go out. Code also merges reliably, where a model might drop a rule without saying so.
- **Using the rules suggestion as it is** and pasting the error there. It would replace the item's rules with the one the error names.
- **Only the form, with no AI.** A real option: it covers most short errors. AI adds the most with long errors, lists of symbols and other languages. Step 1 delivers this option by itself, so stopping after it stays possible.
- **Applying the correction and trying again automatically.** The person decides, and Keynest doesn't act on websites.
- **Reading the error from the page with the companion.** That widens what the extension may read, and belongs to feature 4 of the list.
- **Letting a correction win over the shared list.** A refusal does show that the listed rules are wrong or old, so this would help. But the accepted rule is that the reviewed list wins (ADR-0032 §4), and a pasted text shouldn't change that on the side. It is worth its own decision if owners run into it.

## Choices for the owner, with the maintainer's suggestions

1. **May the error you paste go to the AI provider you pick,** behind its own switch, off by default? Nothing else goes: not the rules in use, the item or the password. Suggestion: yes.
2. **Is the bar 16 of 20, with no mistake that weakens a password unnoticed** (§6)? Suggestion: yes.
3. **Build it in the three steps above, the form without AI first?** Suggestion: yes.

## References

- [ADR-0010](ADR-0010-ephemeral-byok-policy-explanation.md), [ADR-0019](ADR-0019-ai-egress-boundaries.md), [ADR-0030](ADR-0030-policy-interoperability.md), [ADR-0032](ADR-0032-browser-companion.md), [ADR-0038](ADR-0038-ai-plan.md), [ADR-0039](ADR-0039-policy-help.md), [ADR-0042](ADR-0042-any-ai-provider.md), [ADR-0045](ADR-0045-breach-helper.md), [the rules suggestion's success test](../../design/ai/policy-help-success-test.md), [a model of your own](../../operators/ai-own-server.md).
- The pages with real errors are linked where they are used. They were read on January 1, 2027, from stored copies.
