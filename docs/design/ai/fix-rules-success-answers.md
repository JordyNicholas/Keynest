# Fix-rules success test: the expected answers

The rules that each of the [20 errors](fix-rules-success-errors.md) of the [fix-rules success test](fix-rules-success-test.md) states by itself. They aren't the corrected rules of an item: those also depend on the rules it had, and adding the two together is code with its own tests.

The maintainer wrote each answer, and a second reader, an AI agent that saw only the errors, read them separately. The two agreed on the main reading of all 20. The second reader's other readings were settled before anything was built:

- **Error 14** has a second reading that counts: the listed symbols are the ones that count as a special character, and others may still be used.
- **Error 19** was unclear about one symbol, so its text was changed after the second reader saw it, and before anything was built.
- **Error 6** states no rule that Keynest can set: it's about the first character only. Refusing `?` and `!` everywhere would be stricter than the website, so it doesn't count.

Left out because the Password Rules language can't say them: "three of these four kinds", names and usernames, earlier or common passwords, and which character may come first. An answer without them still matches.

| # | Error from | Expected rules | Also a match |
| --- | --- | --- | --- |
| 1 | Roll20 | `allowed: ascii-printable; minlength: 4; maxlength: 40;` | — |
| 2 | Mvelopes | `allowed: upper, lower, digit;` | — |
| 3 | Dell Avamar | `allowed: upper, lower, digit, [-._];` | — |
| 4 | Red Hat CloudForms | `required: upper; required: lower; required: digit; allowed: ascii-printable; minlength: 12; maxlength: 72;` | — |
| 5 | Microsoft Azure | `allowed: ascii-printable; minlength: 8; maxlength: 123;` | — |
| 6 | SAP S/4HANA | No rules | — |
| 7 | DNN (Evoq) | No rules | — |
| 8 | akkudoktor.net | `allowed: ascii-printable; minlength: 6; maxlength: 20;` | — |
| 9 | Movistar (Spain) | No rules | — |
| 10 | DokuWiki password policy plugin | `allowed: ascii-printable; minlength: 12;` | — |
| 11 | Gmail for mobile (Java version) | `` allowed: upper, lower, digit, [-!"#$%&'()*+,./:;<=>?@[\^_`{\|}~]]; `` | — |
| 12 | A site in the dumb password rules list | `allowed: upper, lower, digit, [-!#$%()*+,./:;=?@[^_{}~]];` | — |
| 13 | Auth0 | `allowed: ascii-printable; max-consecutive: 2;` | — |
| 14 | Indiana Uplink | `required: upper; required: lower; required: digit; required: [!#$%*.@^_]; allowed: upper, lower, digit, [!#$%*.@^_]; minlength: 8;` | `required: upper; required: lower; required: digit; required: [!#$%*.@^_]; allowed: ascii-printable; minlength: 8;` |
| 15 | Arlo | No rules | — |
| 16 | Written for the test | `required: digit; allowed: upper, lower, digit; minlength: 6; maxlength: 12;` | — |
| 17 | Written for the test | `required: digit, special; allowed: ascii-printable; maxlength: 24;` | — |
| 18 | Written for the test | `allowed: ascii-printable; maxlength: 28;` | — |
| 19 | Written for the test | `` allowed: upper, lower, digit, [-!#$%()*+,./:;=?@[^_`{\|}~]]; `` | — |
| 20 | Written for the test | `required: upper, lower; required: digit; allowed: ascii-printable; max-consecutive: 2;` | — |
