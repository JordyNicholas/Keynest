# Fix-rules success test (ADR-0046 §6)

**Status: not run yet.** The errors and the expected answers were fixed on January 2, 2027, before the instruction that goes to the provider was written.

It asks whether reading a website's error with AI is good enough to turn on. **Fix the rules** itself doesn't depend on it: the form works without AI.

## The bar

Accepted by the owner with the design (D47): **at least 16 of 20 right, and no wrong answer that weakens a password.** An answer weakens a password when it

- gives a longest length below the website's, or one where the website states none; or
- refuses a whole kind of character, lowercase letters, uppercase letters, numbers or all symbols, that the website accepts.

A wrong list of symbols is an ordinary miss. Below the bar, the AI part stays off and the form stays. A pass counts for one provider and model only.

## The errors

- [The 20 errors](fix-rules-success-errors.md): fifteen from websites or the software they run, each with its source, and five written for the test. Five aren't in English, four state nothing that Keynest can set, five state several rules beyond a range of lengths, and five list symbols.
- [The expected answers](fix-rules-success-answers.md), written by the maintainer and read separately by a second reader who saw only the errors. Both are AI agents working for the owner, so this is a check against slips, not an outside opinion.
- [Other errors](fix-rules-development-errors.json) are kept apart for building. No part of a test error may stand in the instruction.

The design asked for the errors to be on `main` before the instruction was written. `main` was being held still for the 0.2.0 release, so they were pushed to the feature's own branch first, in a commit of their own.

The maintainer had seen the test errors before writing the instruction, because the same maintainer wrote both. To keep the test fair, hints that only the test errors suggested were taken out of the instruction, such as what "three in a row" means, and its examples were reworded wherever they shared 20 characters with a test error. A test checks that none does.

## Run it

This sends the 20 errors to a real provider with your own key. On Gemini's free tier it costs nothing and takes about five minutes. Google may use and review what is sent there; the errors hold nothing private. Nobody else sees or handles the key.

1. **Turn it on.** Set these on your Keynest server and restart it. On the Render [test deployment](../../operators/test-deployment.md), add the second one under **Environment** and choose **Save and deploy**; the others are there already from the [policy help test](policy-help-success-test.md#gemini-on-the-render-test-deployment).
   - `KEYNEST_AI_ENABLED` = `true`
   - `KEYNEST_AI_RULES_ERROR_ENABLED` = `true`
   - `KEYNEST_AI_GEMINI_MODEL` = the model, such as `gemini-3.5-flash-lite`
2. **Run it** in a terminal, in your copy of the repository at the same version as the server, with your site's address. On Windows, use PowerShell:

   ```
   python scripts/policy_help_success_test.py --errors --api https://your-site.example/api/v1
   ```

   It asks for your Keynest email, your Keynest password, a two-step code if that's on, and your Gemini key. The password and the key aren't shown, aren't saved and go only to your server.
3. **Read the result.** It prints each error's result and, at the end, how many match, whether a wrong answer weakens a password, and whether the bar is met. It also writes a CSV file with the answers and nothing secret. Send that file, or the printed summary.

The first complete run counts. An error without an answer, such as when Google is overloaded, is a miss. For another provider, add `--provider` and its ID; each provider and model gets its own table. The same 20 errors may be used once for each pair while the instruction and the fields stay as they are.

Don't use `--only` with a few of these errors before the run: seeing some answers first would spoil the test. To check that the setup works, paste an error of your own in **Fix the rules**.

## Results

None yet.
