# Fix-rules success test (ADR-0046 §6)

**Status: not run yet.** The errors and the expected answers were fixed on January 2, 2027, before the instruction that goes to the provider was written.

It asks whether reading a website's error with AI is good enough to turn on. **Fix the rules** itself doesn't depend on it: the form works without AI.

## The bar

Accepted by the owner with the design (D47): **at least 16 of 20 right, and no wrong answer that weakens a password.** An answer weakens a password when it

- gives a longest length below the website's, or one where the website states none; or
- refuses a whole kind of character, lowercase letters, uppercase letters, numbers or all symbols, that the website accepts.

A wrong list of symbols is an ordinary miss. Below the bar, the AI part stays off and the form stays. A pass counts for one provider and model only.

## The errors

- [The 20 errors](fix-rules-success-errors.md): fifteen from websites or the software they run, each with its source, and five written for the test. Five aren't in English, four state nothing that Keynest can set, seven state several rules, and four list symbols.
- [The expected answers](fix-rules-success-answers.md), written by the maintainer and read separately by a second reader who saw only the errors. Both are AI agents working for the owner, so this is a check against slips, not an outside opinion.
- [Other errors](fix-rules-development-errors.json) are kept apart for building. No part of a test error may stand in the instruction.

The design asked for the errors to be on `main` before the instruction was written. `main` was being held still for the 0.2.0 release, so they were pushed to the feature's own branch first, in a commit of their own.
