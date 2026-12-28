# Policy help success test (ADR-0039 §4)

**Status: not run yet.** It makes live provider calls. It can run with Google Gemini ([ADR-0040](../../architecture/decisions/ADR-0040-gemini-provider.md)) or OpenAI. The owner chose Gemini on its free tier, so the run costs nothing; it waits for his run with a dedicated test key, as [ADR-0010](../../architecture/decisions/ADR-0010-ephemeral-byok-policy-explanation.md) and [ADR-0019](../../architecture/decisions/ADR-0019-ai-egress-boundaries.md) require.

## What it measures

- **Accuracy:** on 20 rule texts copied from real sign-up and change-password pages, how often the suggested rules match rules written by hand.
- **Time:** how long each way takes.

## The bar

The suggestion passes if it matches on **at least 16 of 20** and takes **less time than typing**. If it doesn't, Keynest keeps typing as the main way, says so in the guides, and doesn't start step 2 of the [AI plan](../../architecture/decisions/ADR-0038-ai-plan.md), the operator's own model.

## Method

1. **Collect 20 texts.** Take them from different websites' sign-up or change-password pages, as the pages show them. Include a few that are vague, a few with rules the Password Rules language can't say, and one or two pages with no rules. Record each site's name and the date. Leave out anything personal. **Done:** the [20 texts and their expected rules](policy-help-success-texts.md), collected on December 23, 2026.
2. **Write the expected rules by hand.** For each text, write the Password Rules string and time it. A second reader checks them. **Done** for the expected strings, which are on the same page and checked with Keynest's parser. The time to type each one is yours to measure during the run, along with the time the suggestion takes.
3. **Run the suggestions.** Use an isolated deployment with `KEYNEST_AI_ENABLED=true`, `KEYNEST_AI_RULES_SUGGEST_ENABLED=true` and a reviewed model: `KEYNEST_AI_GEMINI_MODEL` for Gemini, or `KEYNEST_AI_OPENAI_MODEL` for OpenAI. Set them where the API runs. On the Render [test deployment](../../operators/test-deployment.md), follow [Gemini on the Render test deployment](#gemini-on-the-render-test-deployment) below. The local Compose files don't forward AI settings, so on Docker Desktop they need a Compose override file. For Gemini, choose a pinned Flash or Flash-Lite model from Google's models page that the key's tier can use, and enter its bare code, without the `models/` prefix and never a `-latest` alias. Enter the dedicated key in Manager Web. For Gemini, make it a key used only for this test and limited in Google Cloud to the Generative Language API. Open the add form, or **Rotate**, for a website item whose site isn't on the shared list of site rules, open **This website’s own password rules**, and paste each text under **Paste the website’s rules**, with **Google Gemini** chosen if two providers are offered. The key field empties after each request, so paste the key each time; time each suggestion from pressing **Suggest rules** to the rules in step 2, leaving out pasting the key. **See or edit the rules as text** shows the Password Rules string to compare. Afterwards, on Windows, clear the clipboard history (Win+V) if it is on.
   - **If the area doesn't appear,** check both switches and the model name, then sign out and in again.
   - **Free-tier data terms.** On Gemini's free tier, Google may use what is sent to improve its products and people may review it. The 20 texts are public site rules, so that's acceptable for this test; send nothing else.
   - **Quota.** A free-tier key has a small per-minute quota. If a suggestion answers *Too many AI requests right now, or your key’s quota with the provider is used up*, wait a minute and paste the text again; Keynest itself also allows five suggestions a minute per owner. A wait doesn't count against the time with the suggestion.
   - **If the page says *Google Gemini did not accept this key*,** check that the key's restrictions include the Generative Language API.
   - **If most texts say *Keynest couldn’t turn this text into rules*,** the model may be running out of its 512 answer tokens while it thinks. Try a Flash-Lite model before recording a fail.
   - **If every request fails** with *Could not get a suggestion*, Google may have refused the request format or the model name. Check the model name first, then record the outcome; it means the adapter needs a fix, not that the suggestion is bad.
4. **Compare.** A suggestion matches when Keynest's parser reads the same rules from it as from the hand-written string. "No rules" matches a text that has none.
5. **Record.** Write the provider, the model, the date, each result and time, and the total cost the provider's dashboard shows (none on Gemini's free tier). Results are recorded per provider: a pass with Gemini counts for the bar, and a later OpenAI run would get its own table. Never record the key, request IDs or raw provider answers.
6. **Restore.** Set `KEYNEST_AI_RULES_SUGGEST_ENABLED=false` afterwards.

## Gemini on the Render test deployment

The exact steps for the owner's run with a Google key on the free tier. Nobody else sees or handles the key.

1. **A key for the test.** In Google AI Studio, create an API key, or use the one you have. A separate key just for this test is safer. In Google Cloud, open **APIs & Services → Credentials**, open the key, and under **API restrictions** choose **Restrict key** and tick **Generative Language API** only.
2. **A model.** In AI Studio, pick a Flash-Lite or Flash model that your key's free tier lists, and copy its code, for example `gemini-3.5-flash-lite`. Use the bare code: no `models/` prefix and no `-latest`.
3. **A new revision.** If the deployment already [follows `main`](../../operators/test-deployment.md#11-follow-main-automatically), check that Render and Vercel show the same commit, merge nothing until the test ends, skip the two redeploys in steps 4 and 5, and only add the variables in step 4. Otherwise, pick a `REVISION` that includes Gemini support (#599 and this page), as in [step 0 of the test deployment guide](../../operators/test-deployment.md).
4. **The API on Render.** First deploy the new code: **Manual Deploy → Deploy a specific commit**, with `REVISION`. Wait until it shows **Live**, then two more minutes, as the guide's [Render overlaps deploys](../../operators/test-deployment.md#3-render-api-gives-api_origin) explains. Then, in the service's **Environment**, add:
   - `KEYNEST_AI_ENABLED` = `true`
   - `KEYNEST_AI_RULES_SUGGEST_ENABLED` = `true`
   - `KEYNEST_AI_GEMINI_MODEL` = the model code from step 2

   Keep `KEYNEST_KEYRING_ENABLED=false` and the other settings. Choose **Save and deploy**, not "Save, rebuild, and deploy", and wait the same way again.
5. **The Web on Vercel.** Redeploy the Web from the same `REVISION`, as in [step 4 of the guide](../../operators/test-deployment.md). Manager Web changed for Gemini, so an older Web shows no provider choice.
6. **Check.** Sign in. **Account settings → AI settings → AI setup** should show **Google Gemini API key**. A website item's **This website’s own password rules** section should show **Paste the website’s rules**. If either is missing, check the three settings and the model code, then sign out and in again.
7. **Run** steps 3 to 5 of the method above, with the [20 texts](policy-help-success-texts.md).
8. **Restore.** On Render, set `KEYNEST_AI_RULES_SUGGEST_ENABLED=false` and `KEYNEST_AI_ENABLED=false`, or delete them, and choose **Save and deploy**. If you made a key just for this test, delete it in AI Studio.

## Results

| # | Site and date | Matches | Time by hand | Time with the suggestion | Note |
| --- | --- | --- | --- | --- | --- |
| — | Not run yet | | | | |

**Provider:** — **Model:** — **Total cost:** — **Outcome:** —
