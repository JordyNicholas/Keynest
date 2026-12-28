# Policy help success test (ADR-0039 §4)

**Status: ready to rerun.** The first run, on December 28, 2026, stopped after 2 of the first 5 texts matched (see [Results](#results)); the instructions sent to the provider were then improved, the page now says why a suggestion found nothing, and the six texts already used were replaced. It makes live provider calls. It can run with Google Gemini ([ADR-0040](../../architecture/decisions/ADR-0040-gemini-provider.md)) or OpenAI. The owner chose Gemini on its free tier, so a run costs nothing; it is his to run with his own key, as [ADR-0010](../../architecture/decisions/ADR-0010-ephemeral-byok-policy-explanation.md) and [ADR-0019](../../architecture/decisions/ADR-0019-ai-egress-boundaries.md) require.

## What it measures

- **Accuracy:** on 20 rule texts copied from real sign-up and change-password pages, how often the suggested rules match rules written by hand.
- **Time:** how long each way takes.

## The bar

The suggestion passes if it matches on **at least 16 of 20** and takes **less time than typing**. If it doesn't, Keynest keeps typing as the main way, says so in the guides, and doesn't start step 2 of the [AI plan](../../architecture/decisions/ADR-0038-ai-plan.md), the operator's own model.

## Method

1. **Collect 20 texts.** Take them from different websites' sign-up or change-password pages, as the pages show them. Include a few that are vague, a few with rules the Password Rules language can't say, and one or two pages with no rules. Record each site's name and the date. Leave out anything personal. **Done:** the [20 texts](policy-help-success-texts.md).
2. **Write the expected rules by hand.** For each text, write the Password Rules string. A second reader checks them. **Done:** the [expected rules](policy-help-success-answers.md), on their own page, each checked by a test to pass Keynest's own checks unchanged.
3. **Run the suggestions,** with the script (below) or by hand, under the Keynest default account rules, on a deployment with `KEYNEST_AI_ENABLED=true`, `KEYNEST_AI_RULES_SUGGEST_ENABLED=true` and a reviewed model: `KEYNEST_AI_GEMINI_MODEL` for Gemini, or `KEYNEST_AI_OPENAI_MODEL` for OpenAI. On the Render [test deployment](../../operators/test-deployment.md), see [Gemini on the Render test deployment](#gemini-on-the-render-test-deployment). The local Compose files don't forward AI settings, so on Docker Desktop they need a Compose override file.
4. **Time typing.** Time yourself writing the rules for the 20 texts by hand, without looking at the expected rules: the script's `--time-typing` mode shows each text and times you.
5. **Compare.** A suggestion matches when Keynest's answer says the same rules as the expected ones: the same properties and classes, in any order. "No rules" matches the text that has none. The script does this for you. Each miss is then checked against the [expected rules page](policy-help-success-answers.md#notes-for-the-run): a different but sensible reading is noted rather than counted as a miss.
6. **Record.** Write the provider, the model, the date, each result and time, and the total cost the provider's dashboard shows (none on Gemini's free tier). Results are recorded per provider: a pass with Gemini counts for the bar, and a later OpenAI run would get its own table. Never record the key, request IDs or raw provider answers.
7. **Restore.** Set `KEYNEST_AI_RULES_SUGGEST_ENABLED=false` afterwards.

The instructions sent to the provider are tuned on the Password Rules language and on examples of their own, never on the test texts; a test checks that they hold none of the 20 texts.

## Run it with the script

[`scripts/policy_help_success_test.py`](../../../scripts/policy_help_success_test.py) sends each text to your Keynest server's own suggestion route, the same one Manager Web uses, so the provider gets exactly the server's instructions and the answer gets exactly the server's checks. It needs Python 3 and nothing else.

1. In a terminal, in your copy of the repository, updated to the latest `main`, run (on Windows, in PowerShell):

   ```
   python scripts/policy_help_success_test.py --api https://your-site.example/api/v1
   ```

   with your site's address in place of `your-site.example`. Use PowerShell or Windows Terminal: in Git Bash the hidden prompts can show what you type.
2. It asks for your Keynest email, your Keynest password (and a two-step code if that's on) and your AI key. The password and the key aren't shown as you type or paste them, aren't saved anywhere, and go only to your server. The key goes in the same header Manager Web uses.
3. It runs the 20 texts one every 13 seconds, because Keynest allows five suggestions a minute, so a run takes about five minutes. If the provider's quota is used up, it waits a minute and tries that text once more.
4. It prints each text's result and time, the number that match, and writes them to a CSV file in the folder you ran it from. The file holds Keynest's answers and the times, and nothing secret. Send that file, or the printed summary.
5. If you stop it with Ctrl+C, the texts already run are in the file.
6. For the time by hand, run `python scripts/policy_help_success_test.py --time-typing` and write the rules for each text as it shows them. It needs no server and no key.

`--only 3 7` runs just those texts, for a quick check.

## Run it by hand

Open the add form, or **Rotate**, for a website item whose site isn't on the shared list of site rules, open **This website’s own password rules**, and paste each text from the [texts page](policy-help-success-texts.md) under **Paste the website’s rules**, with **Google Gemini** chosen if two providers are offered. The key field empties after each request, so paste the key each time; time each suggestion from pressing **Suggest rules** to the rules in step 2, leaving out pasting the key. **See or edit the rules as text** shows the Password Rules string. Then compare with the [expected rules](policy-help-success-answers.md). Afterwards, on Windows, clear the clipboard history (Win+V) if it is on.

## What the messages mean

- **Free-tier data terms.** On Gemini's free tier, Google may use what is sent to improve its products and people may review it. The 20 texts are public site rules, so that's acceptable for this test; send nothing else.
- **No password rules found** (`NO_RULES`): the provider said the text has no rules. For text 20 that's a match; for any other text it's a miss.
- **Rules Keynest couldn't read** (`UNREADABLE`): the provider answered, but not with Password Rules that Keynest's parser reads cleanly, so Keynest set the answer aside. It counts as a miss.
- **Rules Keynest can't use** (`NOT_USABLE`): Keynest read the rules but can't use them for an item. It counts as a miss.
- **Too many requests or quota used up** (`AI_RATE_LIMITED`): wait a minute and try that text again; a wait doesn't count against the time.
- **Google Gemini did not accept this key** (`AI_PROVIDER_AUTH_FAILED`): check that the key's restrictions include the Generative Language API.
- **If every request fails** (`AI_UNAVAILABLE`), Google may have refused the request format or the model name. Check the model name first, then record the outcome; it means the adapter needs a fix, not that the suggestion is bad.

The same fixed result is in each request's security event (`result=`), never the text or the provider's answer, so an operator can see it in the API log.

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
7. **Run** it [with the script](#run-it-with-the-script) or [by hand](#run-it-by-hand).
8. **Restore.** On Render, set `KEYNEST_AI_RULES_SUGGEST_ENABLED=false` and `KEYNEST_AI_ENABLED=false`, or delete them, and choose **Save and deploy**. If you made a key just for this test, delete it in AI Studio.

## Results

### Run 1, December 28, 2026: stopped

**Provider:** Google Gemini, free tier. **Model:** `gemini-3.5-flash-lite`. **Total cost:** none. **Outcome:** stopped after 5 texts, 2 matching, to fix the instructions.

| # | Site | Result |
| --- | --- | --- |
| 1 | State of Illinois accounts | Match |
| 2 | Kaspersky | Miss: no rules came back |
| 3 | E-Verify | Miss: no rules came back |
| 4 | Brandwatch | Match |
| 5 | FFIEC Central Data Repository | Miss: no rules came back |

A fourth miss would have left the run at most 15 of 20, below the bar. The misses were texts that list or forbid specific symbols. The instructions didn't explain how to write a set of symbols, and a set written with `-` in the middle or `]` inside is refused by Keynest's parser, but the page then said the same thing whether the provider found no rules or wrote rules Keynest couldn't read, so the cause of each miss can't be told now. Text 18 was also tried once with its expected rules pasted in with it, so it doesn't count. These six texts were retired and replaced (see the [expected rules page](policy-help-success-answers.md#texts-retired-after-the-stopped-first-run)).

### Run 2

| # | Site | Matches | Time with the suggestion | Note |
| --- | --- | --- | --- | --- |
| — | Not run yet | | | |

**Provider:** — **Model:** — **Time by hand:** — **Total cost:** — **Outcome:** —
