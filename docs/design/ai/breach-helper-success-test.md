# Breach helper success test (ADR-0045)

**Status: ready, not run.** It asks whether an AI provider reads breach emails well enough to be worth turning on. It makes live calls with the owner's own key, so it is the owner's to run ([ADR-0010](../../architecture/decisions/ADR-0010-ephemeral-byok-policy-explanation.md), [ADR-0019](../../architecture/decisions/ADR-0019-ai-egress-boundaries.md)). Finding the affected logins uses no AI and doesn't depend on it.

## What it measures

Twelve [made-up emails](breach-helper-texts.json), in English and Portuguese, with the expected answer for each: the company, the last day of the breach and what was exposed. One isn't about a breach, and two give no date. The companies, people and numbers in them don't exist, so nothing private is sent.

## The bar

A suggestion, for the owner to change before the run: **at least 10 of 12 with the right company and the right last day, and none that turns an exposed password into "not exposed".** Below it, the AI part stays off and the page keeps the form alone.

A pass shows only that made-up emails work. Real ones are messier. So the owner can also try two or three breach emails of their own, and say only whether each was right.

## How to run it

1. On a server with `KEYNEST_AI_ENABLED=true`, `KEYNEST_AI_BREACH_HELPER_ENABLED=true` and a provider set up, open **Overview → Password health → check which logins a breach affects**.
2. Paste the `text` of one email and choose **Take out private details**. Check that nothing under `gone` is left.
3. Choose **Read the email**, and compare the company, the day and the notes with `expected`.
4. Keynest allows five AI requests a minute, so wait a minute after every five.
5. Record the provider, the model, the date and each result here. Never record a key.

When a provider and model pass, take the line "Nobody has tested reading breach emails with a real key yet" off the page for that pair.

## Limits of the test

The emails and the instruction were written by the same maintainer, in the same days, so the instruction may fit them better than it fits real ones.
