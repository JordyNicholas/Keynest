# ADR 0046 — Fix refused rules: correct a website's rules from its own error

## Status

**Accepted** — January 1, 2027 (America/Sao_Paulo; #636, owner decision D47, [roadmap §7](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions)). Steps 1 and 2, the form and the reading of an error, are built; step 3, the test with a real provider, hasn't run. Each step needs the owner's yes before it merges. It is feature 2 of [the ranked AI features](../../design/ai/next-features.md#2-fix-refused-rules); the owner had asked for its design earlier that day ("Start both").

**Owner decision, January 1, 2027 (D47).** The maintainer summarized the design: a form without AI, built first; AI that fills in that form from a pasted error, off by default, with any provider, where only that error leaves the server; a test with Gemini on 20 errors, with a suggested bar of 16 right and no wrong answer that weakens a password; and no help for sites on the shared list. It asked: "Should I accept and merge this design? Each build step still needs your yes." The owner answered: "Accept the design". So all three suggestions at the end of this page are accepted.

It amends [ADR-0010](ADR-0010-ephemeral-byok-policy-explanation.md) and [ADR-0019](ADR-0019-ai-egress-boundaries.md) for exactly one new kind of AI input and one new kind of answer, described in §4. There is no database migration.

**The owner's requirement, January 1, 2027:** "We will use the Gemini API Key to test all AI features implemented, but they should work regardless of which provider is defined."

## Context

Keynest makes a password, the website refuses it, and the website says why: "Password must not be longer than 18 characters." That sentence is the best description there is of a rule that the site's page never mentioned. Today the owner has to turn it into Password Rules text by hand, such as `maxlength: 18;`, and merge it into whatever rules the item already has.

What exists, checked in the code at `2a7dd46`:

- **An item's own rules** ([ADR-0032](ADR-0032-browser-companion.md) §4): a Password Rules string for one website login. They apply only when the address is `https`, the site isn't on the shared list and **Use websites' own rules** is on. They change only together with a new password.
- **The rules suggestion** ([ADR-0039](ADR-0039-policy-help.md) §2 and §7): the owner pastes a site's rule text, the provider fills 14 fixed fields, Keynest writes the rules from them and two parsers check them. **It starts from nothing each time:** it replaces the item's rules and can't add one rule to them.
- **Account rules still apply wherever an item's own rules allow it** (`PasswordRules.toPolicy`), and alone when it has none. The one exception is the account's own character sets: an item's rules replace them.
- **Any provider** ([ADR-0042](ADR-0042-any-ai-provider.md)): every adapter sends a fixed instruction, one text in a data block and a schema.

**What errors look like.** Three things stand out in the real ones found for this design:

1. **Many name one rule, in a short sentence.** Keycloak, which many sites use for sign-in, has 16 messages for a refused password ([a copy of its English texts](https://gitea-s2i2s.isti.cnr.it/S2i2S-OpenCustomization/s2i2s-theme/raw/commit/2ab26780600d44ee29ef8eaa0d947a05f1c4333f/login/messages/messages_en.properties)), such as "Invalid password: maximum length {0}." Six of them name a rule that Password Rules can say.
2. **Some name several at once:** "Please enter a password containing both numbers and letters that is 6-12 characters long. Please use English characters only." ([a report about next.co.uk](https://bugzilla.mozilla.org/show_bug.cgi?id=1692184)).
3. **Some name nothing useful:** "[Invalid characters in password](https://bugs.launchpad.net/canonical-identity-provider/+bug/1847064)", or that the password is too common or was used before. No model can find a rule that isn't there.

This is a handful of examples, not a survey. They still settle the shape of the feature: reading the error is often the easy part. Adding its rule to the ones in use, without losing or loosening any, is the part that the owner can't easily do by hand.

## Decision

### 1. Two parts, and the useful one needs no AI

**Correcting the rules** uses no AI and is always there. The owner says what the website complained about in a small form, and Keynest adds it to the item's rules and shows what changed.

**Reading the error** is optional. An AI provider fills in that form from the pasted error. It is off until the operator turns on both `KEYNEST_AI_ENABLED` and a new switch, `KEYNEST_AI_RULES_ERROR_ENABLED` (default `false`), so an upgrade sends nothing new.

This is the breach helper's pattern ([ADR-0045](ADR-0045-breach-helper.md) §1). With AI off, or with a provider that does badly, the owner loses the filling in and nothing else.

### 2. What the owner sees

The section **This website's own password rules** gets a new part, **Fix the rules**, on the add form and on **Rotate password**. On **Rotate password**, a link under the new password, **Did the website refuse it?**, opens it and moves the focus there.

1. **Paste the website's error** (only with AI on), choose the provider and press **Read the error**. This fills the form below and goes straight on to step 3.
2. **What did the website say?** The form, with these fields:
   - at least and at most how many characters;
   - must include: a lowercase letter, an uppercase letter, a letter of either kind, a number, a symbol, a number or symbol;
   - doesn't accept: lowercase letters, uppercase letters, numbers, symbols, spaces;
   - the symbols it refuses, or the only ones it accepts;
   - the symbols that a required one must be among;
   - the most times one character may repeat in a row.

   These hold what the 14 fields of ADR-0039 §7 can say, so nothing that a model read and that changes the rules is hidden. The one left out is "spaces are accepted". Without it Keynest may leave spaces out of its passwords, which every website takes.
3. **The corrected rules,** in plain words, as changes: "Longest length: 128 → 18". They compare what Keynest uses for this item now with what it would use, account rules included, by what each comes to: the lengths, the characters a password may hold, the kinds it must include and the repeat limit. So "no character sets" and "every printable character" count as the same, so a first correction doesn't show a change that isn't one. Old rules that had to go are listed apart. Then **Use these rules for this item**, the same button as today. Nothing applies before it, and nothing is saved before the owner saves the form with a new password.

Keynest then makes the next password with the corrected rules. If the website refuses that one too, the owner does the same again, and the rules build up.

**The whole round works best on Rotate password,** where the owner can make a password, try it on the website and correct the rules before saving. With **Generate on save** on the add form, the item is already saved when the website refuses its password, so the correction happens on **Rotate password** too.

**A check that needs no AI and sends nothing.** If the refused password is still in the form's field, the page tests it in the browser against the item's corrected rules, without the account's. If it still fits them, these rules don't explain why the website refused it, and the page says: "The password the website refused still fits these rules. Check the error again: something may be missing." This can catch a rule that the owner or the model missed. A refused password that was already saved isn't on the page, so it can't be tested.

**When Keynest can't correct the rules,** it says why and what to do instead:

| Case | What the page says |
| --- | --- |
| The site is on the shared list | Its listed rules win, as today. The generator's own options can still make a shorter or simpler password within them |
| Websites' own rules are off, or the address isn't `https` | The existing messages for an item's own rules |
| The error gives no usable rule ("too long", "already used", "too common") | It names no rule Keynest can set. Look for the rules on the site's page, or set a length below the refused one, or just make another password |
| The correction changes nothing | Keynest's rules already cover this. The website may have another rule, or one of these may be wrong: **Change the rules** shows them |
| The error is impossible by itself, or together with the account's rules | No password can meet this. Nothing changes, and the form stays open to correct |

### 3. How a correction is added

`POST /api/v1/vault/item-rules/correct` takes the rules in use and the form's fields. It answers the corrected rules, as text and as structured fields, the old rules that had to go, the account rules that are weaker now, and what applies to the item before and after. It calls no provider, stores nothing and is `no-store`. It checks the session and the CSRF value, and it joins the routes with a rate limit, as the account rules' convert route does. A new class in `libs/keynest-policy` does the work on parsed rules, not on text.

**Where it starts:** the item's own rules in use on the form, not ones the owner is still editing. An item without any starts from the account's own character sets, if it has some, because an item's rules would otherwise replace them and quietly allow more. The other account rules aren't copied in, because they still apply to the result. So "at most 18 characters" alone gives `allowed: ascii-printable; maxlength: 18;` under the default account rules, and the account's minimum of 16 still applies.

**The principle: a refusal that names a rule means Keynest's rules were too loose.** They allowed a password that the website doesn't. So a correction only narrows them:

- the longer of two minimums, the shorter of two maximums and the lower repeat limit;
- only the characters that both allow;
- every required kind from both, leaving out one that another already covers.

**Where the two can't both be true, the website's error wins,** because it is newer and comes from the check itself. Each old rule that goes is listed with the changes:

| Conflict | Result |
| --- | --- |
| A minimum above the maximum | Only the lengths that the error names |
| No character in common, or only a space | The characters that the error allows |
| Both allow symbols, with none in common | The error's symbols |
| The error requires a kind that the old rules don't allow | That kind becomes allowed |
| An old required kind that no allowed character can meet any more | It goes, also when only a space is left of it |
| Still no possible password, such as more required kinds than characters, or more than eight required kinds | The error's rules alone |

**Two easy mistakes** that the code must avoid:

- `PasswordRules` adds every required character to the allowed ones. So a forbidden `#` must leave the required symbols first, or it comes back.
- The class `special` includes the space. A website that asks for a symbol rarely means a space. So a symbol that the error requires is never a space, and a correction never allows a space that the old rules didn't.

The result goes through the two parsers of ADR-0039 §2: Password Rules, written and read back to the same rules with no notes, and the policy schema.

**Tried in a prototype,** outside the repository, with the real parser and writer and the default account rules: 200,000 random pairs of rules.

- Every result stayed within the error's rules, and within the old ones too whenever nothing had to go.
- Every result read back as exactly the same rules, and none gained a space.
- 1,108 pairs fell back to the error's rules alone. For 193, no password could meet the error's rules together with the account's.

Random rules clash far more often than real ones, so these counts aren't a forecast. The prototype doesn't prove the final code either; the same properties become a test. It didn't cover an account with character sets of its own.

**What the fields can't say,** and so is left out: "three of these four kinds", names, words and earlier passwords. "At least 2 numbers" becomes "a number". Password Rules can't say these either. The page lists this beside the form.

**Narrower isn't always stronger.** "At most 8 characters" makes a weaker password, whether the website really said it or not. The page shows, as today, what is weaker than the account rules, warns below 8 characters, and Keynest doesn't make passwords shorter than that.

### 4. What is sent, and the amendment to ADR-0010 and ADR-0019

`POST /api/v1/ai/rules/read-error` takes `providerId`, `text` and the key, or `savedKey`.

| | Reading a website's error |
| --- | --- |
| Input to the provider | A fixed instruction, then the pasted error in a delimited data block. Nothing else. **The request has no field for the rules in use, the item or the password,** so no adapter can send them by mistake |
| What it reveals | The error as pasted. It can name the site, and sometimes quotes a character of the refused password |
| Output schema | The 14 fixed fields of ADR-0039 §7, unchanged. Every field required, no others |
| What reaches the page | **New: the fields themselves,** to fill in the form. Until now only the rules that Keynest wrote from them did. They are yes or no values, numbers and lists of symbols. The server keeps only ASCII punctuation in the lists, each character once, before it answers, so no word that the model wrote gets through |
| Authority | None. The answer fills a form; the owner decides to use the rules and saves |
| Bounds | 1,000 characters, where the rules suggestion takes 2,048: an error is short, and a low limit stops a whole page from being pasted by accident. Inbound body 8 KiB. The same key handling, timeouts, output limits, one more attempt and limits on how many requests run as the other AI routes, shared with them, and the same limit per address |
| Events and logs | A fixed `AI_RULES_ERROR_READ` event with `FOUND`, `NO_RULES`, `UNREADABLE` or the error code. The text, the fields and the key are never logged or stored |

**What is refused before sending.** The browser refuses text that holds the form's password or username of 4 characters or more, as today. Only the browser can check those two. New here: the browser and the server both refuse text with an email address or a link, and the page says what to take out. An email address here has a letter or digit before the `@` and a site name after it. A link is an address with a scheme, `www.` or a path. The breach cleaner's wider patterns aren't used, because they take a list of symbols such as `!@#.` for an address. The browser and the server each have these two rules, tested with the same examples. A plain site name such as `acme.com` may stay. A website's error is shown to someone who is signed in or signing up, so it is likelier than a page of rules to address them. Refusing is enough here, because an error rarely holds one. The breach helper cleans its text because nearly every breach email does.

**What can still go out.** The site's name, a person's name, a username that isn't in the form, or the item's *saved* password on **Rotate**, which isn't on the page to compare with. No site seen for this design prints a password in an error. The page shows the text before it goes and asks for the error only.

**Its own instruction.** The rules suggestion's instruction stays word for word as it is, because its test result depends on it. Errors need other examples: what the site says about the refused password ("yours has 24 characters") isn't a rule, and "can't be longer than 18" and "contains characters that aren't allowed: # %" are. The text stays data, never instructions, and safety rests on the fields and the parsers, not on the prompt.

The evidence table that ADR-0019 asks for with each use of AI is in [ADR-0019](ADR-0019-ai-egress-boundaries.md).

### 5. Any provider

Each adapter gets one more method that sends this instruction and text with the schema it already sends. That covers every kind in ADR-0042: Gemini, OpenAI, Anthropic, the providers that share an adapter (step 5's included, once built) and the operator's own servers, with or without a key. **No new destination, no wording for one provider and no new limit per provider.** The page keeps the provider's data notice and the "not tried yet" label.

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
- **Each has the expected answer, as the error's own rules,** checked by a second reader who sees only the errors. Other sensible readings are listed before the run. The AI route's answer also carries the rules that Keynest writes from the fields, and the script compares those, so two ways to say the same thing both count. It doesn't compare the corrected rules: old rules could hide a misreading, and adding them together is code, tested in §7.
- **The errors and the answers are in `main` before the instruction is written.** (Built on January 2, 2027 with one change: `main` was held still for the 0.2.0 release, so they were pushed to step 2's branch first, in a commit of their own.) In run 3 of the rules suggestion, both were written in the same days. Other errors, kept apart, are for developing ([the list](../../design/ai/fix-rules-development-errors.json)), and a test checks that no part of a test error stands in the instruction. The same maintainer still writes both, which the result page says.
- **With the owner's Gemini key,** on the free tier, through the existing script, which gains a mode for errors. About five minutes, at no cost. The first complete run counts, and an error without an answer, such as when Google is overloaded, is a miss, as in run 3.

**The bar, accepted with this design; the owner can still change it before the run: at least 16 of 20 right, and no wrong answer that weakens a password.** Weakening means a maximum length below the website's, or not accepting a whole kind (lowercase letters, uppercase letters, numbers or all symbols) that the website accepts. A wrong list of symbols is an ordinary miss. Below the bar, the AI part stays off and the form stays.

A pass counts for that provider and model only. The same twenty may be used once for each other pair while the instruction and the fields stay the same.

### 7. Tests

- **Adding a correction:** a first correction lists only real changes; each conflict and trap of §3, an account with its own character sets and no item rules, and the prototype's properties over random rules.
- **The correct route:** rules it can't read, rules longer than the limit, an impossible result, another owner's account rules never used, no provider call, H2 and PostgreSQL.
- **The AI route:** either switch off, anonymous, a wrong body, an email address, a link, too long, over the limits: a fixed error and zero provider calls. Made-up answers with other fields, free text, contradictions, words in a symbol list, instructions followed and the key.
- **Every adapter** against its local stand-in, with the exact text and instruction checked, and a test with distinct rules, label, address and username in the item that none of them is in the request.
- **Logs:** the T11 canary gains a pasted error and a refused answer.
- **Manager Web:** the form without AI, every field that changes the rules shown, filled by AI and then changed by hand, a late answer after the owner went on, the refused password tested in the browser only, each message of §2, keyboard use and the phone width.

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
- **A wrong reading that looks right.** The checks catch contradictions, and sometimes a missed rule, not every mistake. The owner is the last check.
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

## Choices the owner made (D47), with the maintainer's suggestions

The owner accepted all three suggestions.

1. **May the error you paste go to the AI provider you pick,** behind its own switch, off by default? Nothing else goes: not the rules in use, the item or the password. Suggestion: yes.
2. **Is the bar 16 of 20, with no wrong answer that weakens a password** (§6)? Suggestion: yes.
3. **Build it in the three steps above, the form without AI first?** Suggestion: yes.

## References

- [ADR-0010](ADR-0010-ephemeral-byok-policy-explanation.md), [ADR-0019](ADR-0019-ai-egress-boundaries.md), [ADR-0030](ADR-0030-policy-interoperability.md), [ADR-0032](ADR-0032-browser-companion.md), [ADR-0038](ADR-0038-ai-plan.md), [ADR-0039](ADR-0039-policy-help.md), [ADR-0042](ADR-0042-any-ai-provider.md), [ADR-0045](ADR-0045-breach-helper.md), [the rules suggestion's success test](../../design/ai/policy-help-success-test.md), [a model of your own](../../operators/ai-own-server.md).
- The pages with real errors are linked where they are used. They were read on January 1, 2027, from stored copies.
