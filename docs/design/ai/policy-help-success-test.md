# Policy help success test (ADR-0039 §4)

**Status: not run yet.** It makes live provider calls. It waits for a dedicated test key and the owner's decision on the cost, as [ADR-0010](../../architecture/decisions/ADR-0010-ephemeral-byok-policy-explanation.md) and [ADR-0019](../../architecture/decisions/ADR-0019-ai-egress-boundaries.md) require.

## What it measures

- **Accuracy:** on 20 rule texts copied from real sign-up and change-password pages, how often the suggested rules match rules written by hand.
- **Time:** how long each way takes.

## The bar

The suggestion passes if it matches on **at least 16 of 20** and takes **less time than typing**. If it doesn't, Keynest keeps typing as the main way, says so in the guides, and doesn't start step 2 of the [AI plan](../../architecture/decisions/ADR-0038-ai-plan.md), the operator's own model.

## Method

1. **Collect 20 texts.** Take them from different websites' sign-up or change-password pages, as the pages show them. Include a few that are vague, a few with rules the Password Rules language can't say, and one or two pages with no rules. Record each site's name and the date. Leave out anything personal. **Done:** the [20 texts and their expected rules](policy-help-success-texts.md), collected on December 23, 2026.
2. **Write the expected rules by hand.** For each text, write the Password Rules string and time it. A second reader checks them. **Done** for the expected strings, which are on the same page and checked with Keynest's parser. The time to type each one is yours to measure during the run, along with the time the suggestion takes.
3. **Run the suggestions.** Use an isolated deployment with `KEYNEST_AI_ENABLED=true`, `KEYNEST_AI_RULES_SUGGEST_ENABLED=true`, the reviewed `KEYNEST_AI_OPENAI_MODEL` and the dedicated key, entered in Manager Web. Paste each text into **Suggest from the site’s text** and time it from paste to the filled field.
4. **Compare.** A suggestion matches when Keynest's parser reads the same rules from it as from the hand-written string. "No rules" matches a text that has none.
5. **Record.** Write the model, the date, each result and time, and the total cost the provider's dashboard shows. Never record the key, request IDs or raw provider answers.
6. **Restore.** Set `KEYNEST_AI_RULES_SUGGEST_ENABLED=false` afterwards.

## Results

| # | Site and date | Matches | Time by hand | Time with the suggestion | Note |
| --- | --- | --- | --- | --- | --- |
| — | Not run yet | | | | |

**Model:** — **Total cost:** — **Outcome:** —
