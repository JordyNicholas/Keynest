# Policy help success test (ADR-0039 §4)

**Status: run 3 passed the accuracy bar, narrowly, with 16 of 20 matching (see [Results](#run-3-december-31-2026-passed-narrowly)).** It ran on December 31, 2026, with the design of [ADR-0039 §7](../../architecture/decisions/ADR-0039-policy-help.md#7-the-second-try-d40-december-28-2026). Speed against typing wasn't measured, by the owner's choice, so the run shows accuracy only. The suggestion stays off by default, behind its own switch, and typing stays the main way to enter a website's own rules. The test makes live provider calls with Google Gemini ([ADR-0040](../../architecture/decisions/ADR-0040-gemini-provider.md)), OpenAI or Anthropic, and is the owner's to run with his own key, as [ADR-0010](../../architecture/decisions/ADR-0010-ephemeral-byok-policy-explanation.md) and [ADR-0019](../../architecture/decisions/ADR-0019-ai-egress-boundaries.md) require.

## What it measures

- **Accuracy:** on 20 rule texts copied from real sign-up and change-password pages, how often the suggested rules match rules written by hand.
- **Time:** how long each way takes.

## The bar

The suggestion passes if it matches on **at least 16 of 20** and takes **less time than typing**. If it doesn't, Keynest keeps typing as the main way, says so in the guides, and doesn't start step 2 of the [AI plan](../../architecture/decisions/ADR-0038-ai-plan.md), the operator's own model.

For run 3 the owner chose not to time typing (D40), so it measures accuracy only: 16 of 20 is the bar, and the results say plainly that speed against typing wasn't measured.

## Method

1. **Collect 20 texts.** Take them from different websites' sign-up or change-password pages, as the pages show them. Include a few that are vague, a few with rules the Password Rules language can't say, and one or two pages with no rules. Record each site's name and the date. Leave out anything personal. **Done for run 3:** [20 new texts](policy-help-success-texts.md), none used before. Texts used in a run are kept only as [development cases](policy-help-development-texts.json).
2. **Write the expected rules by hand.** For each text, write the Password Rules string. A second reader checks them. **Done for run 3:** the [expected rules](policy-help-success-answers.md), on their own page, written before any code was tuned and checked by a second reader who saw only the texts; where the two readings differed, both count, fixed before the run. A test checks that each can be reached through Keynest's checks.
3. **Run the suggestions,** with the script (below) or by hand, under the Keynest default account rules, on a deployment with `KEYNEST_AI_ENABLED=true`, `KEYNEST_AI_RULES_SUGGEST_ENABLED=true` and the provider named in `KEYNEST_AI_PROVIDERS`. On the Render [test deployment](../../operators/test-deployment.md), see [Gemini on the Render test deployment](#gemini-on-the-render-test-deployment). The local Compose files don't forward AI settings, so on Docker Desktop they need a Compose override file.
4. **Time typing** (not in run 3, by the owner's choice). Time yourself writing the rules for the 20 texts by hand, without looking at the expected rules: the script's `--time-typing` mode shows each text and times you.
5. **Compare.** A suggestion matches when Keynest's answer says the same rules as the expected ones, or as a second reading listed beside them: the same properties and classes, in any order. "No rules" matches the text that has none. The script does this for you. For run 3 every sensible reading is listed before the run, so any other answer counts as a miss.
6. **Record.** Write the provider, the model, the date, each result and time, and the total cost the provider's dashboard shows (none on Gemini's free tier). Results are recorded per provider and model: a pass with Gemini counts for the bar, and each other provider gets its own table. Run 3's 20 texts may be used once for each provider and model while the shared instructions and fields stay as they were in run 3, because nothing was tuned on them ([ADR-0042 §6](../../architecture/decisions/ADR-0042-any-ai-provider.md#6-honest-about-what-hasnt-been-tried)). A passing pair is then marked as tried in code. Never record the key, request IDs or raw provider answers.
7. **Restore.** Set `KEYNEST_AI_RULES_SUGGEST_ENABLED=false` afterwards.

The instructions sent to the provider describe the fields and give examples of their own. The fields were designed from the 26 texts of runs 1 and 2. The 20 new texts and their expected rules were written down while the code was being written, before the instructions were finished; three phrases in the draft instructions that echoed them were taken out, and a test checks that no part of a test text appears in the instructions.

## Run it with the script

[`scripts/policy_help_success_test.py`](../../../scripts/policy_help_success_test.py) sends each text to your Keynest server's own suggestion route, the same one Manager Web uses, so the provider gets exactly the server's instructions and the answer gets exactly the server's checks. It needs Python 3 and nothing else.

1. In a terminal, in your copy of the repository, updated to the latest `main`, run (on Windows, in PowerShell):

   ```
   python scripts/policy_help_success_test.py --api https://your-site.example/api/v1
   ```

   with your site's address in place of `your-site.example`. It tests Gemini; add `--provider openai` or `--provider anthropic`, or another provider's id, for any other your server offers. Use PowerShell or Windows Terminal: in Git Bash the hidden prompts can show what you type.
2. It asks for your Keynest email, your Keynest password (and a two-step code if that's on) and your AI key. The password and the key aren't shown as you type or paste them, aren't saved anywhere, and go only to your server. The key goes in the same header Manager Web uses.
3. It runs the 20 texts one every 13 seconds, because Keynest allows five suggestions a minute, so a run takes about five minutes. If the provider's quota is used up, it waits a minute and tries that text once more.
4. It prints the provider and the model first, for the record, then each text's result and time, the number that match, and writes them to a CSV file in the folder you ran it from. The file holds Keynest's answers and the times, and nothing secret. Send that file, or the printed summary.
5. If you stop it with Ctrl+C, the texts already run are in the file.
6. Run 3 doesn't time typing. To time it anyway, run `python scripts/policy_help_success_test.py --time-typing` and write the rules for each text as it shows them. It needs no server and no key.

`--only 3 7` runs just those texts, for a quick check.

## Run it by hand

Open the add form, or **Rotate**, for a website item whose site isn't on the shared list of site rules, open **This website’s own password rules**, and paste each text from the [texts page](policy-help-success-texts.md) under **Paste the website’s rules**, with **Google Gemini** chosen if more than one provider is offered. The key field empties after each request, so paste the key each time; time each suggestion from pressing **Suggest rules** to the rules in step 2, leaving out pasting the key. **See or edit the rules as text** shows the Password Rules string. Then compare with the [expected rules](policy-help-success-answers.md). Afterwards, on Windows, clear the clipboard history (Win+V) if it is on.

## What the messages mean

- **Free-tier data terms.** On Gemini's free tier, Google may use what is sent to improve its products and people may review it. The 20 texts are public site rules, so that's acceptable for this test; send nothing else.
- **No password rules found** (`NO_RULES`): the provider said the text has no rules. For the one text with no rules that's a match; for any other text it's a miss.
- **Rules Keynest couldn't read** (`UNREADABLE`): the provider's fields contradicted each other, such as a shortest length above the longest, or gave rules that failed Keynest's checks, so Keynest set them aside. It counts as a miss.
- **Rules Keynest can't use** (`NOT_USABLE`): Keynest read the rules but can't use them for an item. It counts as a miss.
- **Too many requests or quota used up** (`AI_RATE_LIMITED`): wait a minute and try that text again; a wait doesn't count against the time.
- **Google Gemini did not accept this key** (`AI_PROVIDER_AUTH_FAILED`): check that the key's restrictions include the Generative Language API.
- **No answer from the provider** (`AI_UNAVAILABLE` or `AI_TIMEOUT`): Keynest already tried once more if the provider answered 502, 503 or 529 or couldn't be reached. It counts as a miss. If every request fails, Google may have refused the request format or the model name: check the model name first, then record the outcome.

The same fixed result is in each request's security event (`result=`), with the provider's HTTP status (`provider_status=`, `0` when no answer came back) and the number of attempts (`attempts=`), never the text or the provider's answer, so an operator can see in the API log why a request failed.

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

A fourth miss would have left the run at most 15 of 20, below the bar. The misses were texts that list or forbid specific symbols. The instructions didn't explain how to write a set of symbols, and a set written with `-` in the middle or `]` inside is refused by Keynest's parser, but the page then said the same thing whether the provider found no rules or wrote rules Keynest couldn't read, so the cause of each miss can't be told now. Text 18 was also tried once with its expected rules pasted in with it, so it doesn't count. These six texts were retired and replaced (they are now [development cases](policy-help-development-texts.json)).

### Run 2, December 28, 2026: below the bar

**Provider:** Google Gemini, free tier. **Model:** `gemini-3.5-flash-lite`. **Deployed:** `main` at 271567a, with #602, #604 and #603. **How:** the [script](#run-it-with-the-script), from the owner's Windows computer. **Total cost:** none. **Time by hand:** not measured; the owner dropped that half of the test, so this run says nothing about whether the suggestion is faster than typing. **Outcome:** **6 of 20 match, below the bar of 16.** Even if all seven provider failures had matched, the run would have reached 13.

| # | Site | Result | Seconds | Note |
| --- | --- | --- | --- | --- |
| 1 | Community College of Allegheny County | Miss: provider failure (`AI_UNAVAILABLE`, 502) | 13.5 | |
| 2 | Access Indiana | Miss: `UNREADABLE` | 3.7 | |
| 3 | BYOND | Miss: `UNREADABLE` | 3.9 | |
| 4 | Southern Utah University | Match | 11.3 | |
| 5 | Cambridge Core | Miss: `UNREADABLE` | 1.7 | |
| 6 | LEGO account | Match | 1.8 | |
| 7 | California Water Boards | Match | 1.2 | |
| 8 | AmeriCorps | Miss: wrong rules | 1.3 | `required: upper, lower` asks for a letter of either case; the text requires both |
| 9 | State of Utah Finance support | Miss: provider failure (`AI_UNAVAILABLE`, 502) | 1.0 | |
| 10 | Jupiter Asset Management | Match | 3.9 | |
| 11 | NS&I | Miss: provider failure (`AI_UNAVAILABLE`, 502) | 7.1 | |
| 12 | American Express savings | Miss: provider failure (`AI_UNAVAILABLE`, 502) | 1.1 | |
| 13 | Purdue University | Miss: `UNREADABLE` | 1.8 | |
| 14 | University of Missouri System | Miss: `UNREADABLE` | 5.2 | |
| 15 | University of Texas at El Paso | Miss: provider failure (`AI_UNAVAILABLE`, 502) | 1.8 | |
| 16 | Darlington Borough Council | Match | 5.4 | |
| 17 | U.S. Government Publishing Office | Miss: `UNREADABLE` | 1.1 | |
| 18 | Portal das Finanças (Portugal) | Match | 2.7 | |
| 19 | Kraken | Miss: provider failure (`AI_UNAVAILABLE`, 502) | 0.7 | |
| 20 | Kathmandu | Miss: provider failure (`AI_UNAVAILABLE`, 502) | 1.2 | The text has no rules, but the provider didn't answer |

**What the results show.**
- **Symbol sets:** all six `UNREADABLE` answers are for texts whose expected rules have a custom set of symbols, and none of the six matches needs one. Every text with a custom set either came back `UNREADABLE` or failed at the provider. So the model still doesn't write a set Keynest's parser reads cleanly, despite the new instructions. This is inferred: Keynest keeps neither the model's text nor the pasted text, so the exact answers can't be seen.
- **Provider failures:** seven requests answered `502 AI_UNAVAILABLE`, which the API log records with no more detail. The Gemini adapter gives that code for any answer from Google other than 200, 401, 403, 429 or a bad-key 400, and when the connection fails. The cause, for example a busy free-tier model, wasn't recorded.
- **Wrong rules:** text 8's answer joins upper and lower into one `required`, which means either case, where the text requires both.
- **Speed:** the 13 requests that got an answer took 1.1 to 11.3 seconds, 3.5 on average.

### Run 3, December 31, 2026: passed, narrowly

Recorded before the run, on December 28, 2026: it uses the [20 new texts](policy-help-success-texts.md) and the design of [ADR-0039 §7](../../architecture/decisions/ADR-0039-policy-help.md#7-the-second-try-d40-december-28-2026); the bar is 16 of 20; typing isn't timed, by the owner's choice; and if it misses, the AI plan stops for good.

**Provider:** Google Gemini, free tier. **Model:** `gemini-3.5-flash-lite`. **Deployed:** `main` at 36b2f5a (#609), the live Render deploy for the whole run. **How:** the [script](#run-it-with-the-script), from the owner's Windows computer, 13:22 to 13:28 UTC. **Total cost:** none. **Time by hand:** not measured, by the owner's choice. **Outcome:** **16 of 20 match, the bar exactly.**

| # | Site | Result | Seconds | Note |
| --- | --- | --- | --- | --- |
| 1 | Oxbury Bank | Match | 4.7 | |
| 2 | Carleton University (MC1) | Match | 4.0 | Answered on the second attempt |
| 3 | FIFA World Cup 2026 ticketing | Match | 3.8 | |
| 4 | UCL (University College London) | Miss: wrong rules | 2.7 | Left `@` and `"` out of the allowed symbols; stricter than the text |
| 5 | CVS Pharmacy | Match | 7.7 | Answered on the second attempt |
| 6 | KADOKAWA ID (Japan) | Match | 2.8 | |
| 7 | Passport Seva (India) | Match | 2.2 | |
| 8 | Nintendo Account | Match | 2.0 | |
| 9 | GlobalSign (Pickup Password) | Match | 1.7 | |
| 10 | Login.gov | Match | 2.3 | |
| 11 | FirstEnergy | Match | 1.8 | |
| 12 | MyDisney (Disney, Peru Spanish) | Match | 2.1 | |
| 13 | Inland Revenue myIR (New Zealand) | Match (no rules) | 2.5 | |
| 14 | Deutsche Bahn bahn.business | Match | 1.4 | |
| 15 | Alberta Netcare | Miss: provider failure (`AI_UNAVAILABLE`, 502) | 3.4 | Google answered 503 on both attempts |
| 16 | myGov (Australia) | Miss: wrong rules | 2.8 | A repeat limit of 1, where the text gives none, 2 or 3; stricter than the text |
| 17 | U.S. Bank | Match | 1.3 | |
| 18 | GitHub | Miss: wrong rules | 1.2 | A minimum of 8 with nothing required, which allows passwords the site refuses |
| 19 | Blizzard Battle.net | Match | 2.0 | |
| 20 | UFCU (University Federal Credit Union) | Match | 1.0 | |

**What the results show.**
- **The fields worked:** every answer was read, and no text came back `UNREADABLE`. All five texts that list the only symbols allowed (2, 6, 11, 16 and 20) got the right set; text 16 missed only on its repeat limit. In run 2, every text with a symbol list missed.
- **The retry worked, and the cause of a failure now shows:** texts 2 and 5 failed once at Google and were answered on the second attempt. Text 15 got 503, Google's "overloaded", on both attempts; the API log records `provider_status=503 attempts=2`.
- **Three wrong answers:** two are stricter than the text (4 and 16), so they would only refuse some passwords the site accepts. One is weaker (18): it drops GitHub's "a number and a lowercase letter" for passwords under 15 characters, so it could give a password the site refuses. The page shows suggested rules for the owner to check before use, which is the guard for this case.
- **Speed:** the 19 requests that got an answer took 1.0 to 7.7 seconds, 2.6 on average.

**Why it's a narrow pass.**
- 16 of 20 is the bar exactly: one more miss would have failed it.
- The texts weren't fully blind. They were collected and given expected rules while the design was being built, and three phrases in the draft instructions that echoed them were taken out before the run (see [Method](#method)).
- Before this run, the owner reported other runs in which the same text failed once and passed another time. Those runs aren't in the test site's API log, which holds no rules suggestions between the December 28 deploy of #609 and this run, so their results haven't been seen or checked. This record counts only the run above, whose log matches its results file.

**After the run.** By the owner's choice, both AI switches stay on for the test site, because the saved AI key is built next; the Restore steps above are for other deployments. The suggestion is still off by default everywhere else.
