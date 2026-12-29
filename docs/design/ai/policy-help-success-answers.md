# Policy help success test: the expected rules

The rules expected from each of the [20 texts](policy-help-success-texts.md) of run 3 of the [policy help success test](policy-help-success-test.md) (ADR-0039 §4). Keep this page closed while you run the test by hand.

The expected rules were written from each text before the run, by one reader and then, separately, by a second reader who saw only the texts. They agreed on 17 texts. For the other 3 the expected rules and any second reading that also counts were settled before the run; nothing is added once it starts. Each is shown in the form Keynest writes and put through Keynest's own Password Rules parser. A test, `PolicyHelpSuccessTextsTest`, checks that a provider filling in the fields for each one gets exactly those rules back through every check, so a miss in a run is the provider's, not the test's. A suggestion matches when Keynest's answer says the same rules: the same properties and classes, in any order.

Some rules can't be written in the Password Rules language, so they're left out of the expected rules:
- "three of the four kinds of character" and "two of the three categories";
- names, usernames, email addresses, easy words, sequences such as 1234, and earlier passwords;
- expiry, and how soon a password can be changed again;
- a length that depends on which characters are used;
- letters with accents and other letters outside A to Z.

A suggestion that leaves them out still matches.

| # | Site and page | Expected rules | Also a match |
| --- | --- | --- | --- |
| 1 | Oxbury Bank ([page](https://help.oxbury.com/hc/en-gb/articles/4406062988956-Can-I-have-special-characters-in-my-password-and-username)) | `required: lower; required: upper; required: special; required: digit; allowed: ascii-printable; minlength: 8;` | — |
| 2 | Carleton University (MC1) ([page](https://carleton.ca/its/help-centre/cu-faq/password-requirements)) | `required: lower; required: upper; required: digit; allowed: upper, lower, digit, [!._]; minlength: 8; maxlength: 15;` | — |
| 3 | FIFA World Cup 2026 ticketing ([page](https://gpcustomersupportfwc2026.tickets.fifa.com/hc/en-gb/articles/29725335324701-8-I-cannot-find-a-suitable-password-that-meets-the-requirements-What-should-I-do)) | `allowed: ascii-printable; minlength: 8; maxlength: 255;` | — |
| 4 | UCL (University College London) ([page](https://www.ucl.ac.uk/isd/our-services/user-ids-and-passwords/manage-your-ucl-password-using-myaccount/choosing-acceptable-password)) | `` allowed: upper, lower, digit, [- !"#$%&'()*+,./;<=>?@[^_`{}]]; minlength: 10; maxlength: 30; `` | — |
| 5 | CVS Pharmacy ([page](https://www.cvs.com/retail/help/help-subtopic-sign-in-and-account-faqs)) | `required: digit; required: upper, lower; allowed: ascii-printable; minlength: 8; maxlength: 64;` | — |
| 6 | KADOKAWA ID (Japan) ([page](https://members-help.kadokawa.co.jp/hc/en-us/articles/4441729617049-How-many-characters-types-of-characters-can-I-set-in-my-KADOKAWA-ID-password)) | `` allowed: upper, lower, digit, [-!"#$%&'()*+,./:;=?@[\^_`{\|}~]]; minlength: 8; maxlength: 64; `` | — |
| 7 | Passport Seva (India) ([page](https://portal2.passportindia.gov.in/AppOnlineProject/onlineHtml/passwordPolicy.html)) | `` required: digit; required: lower; required: upper; required: [-!"#$%&'()*+,./:;<=>?@[\^_`{\|}~]]; allowed: upper, lower, digit, [-!"#$%&'()*+,./:;<=>?@[\^_`{\|}~]]; minlength: 8; maxlength: 14; `` | — |
| 8 | Nintendo Account ([page](https://en-americas-support.nintendo.com/app/answers/detail/a_id/15994)) | `allowed: ascii-printable; max-consecutive: 2; minlength: 8; maxlength: 20;` | — |
| 9 | GlobalSign (Pickup Password) ([page](https://support.globalsign.com/account-finance/password-specifications-and-requirements)) | `allowed: upper, lower, digit; minlength: 8;` | — |
| 10 | Login.gov ([page](https://login.gov/help/trouble-signing-in/forgot-your-password/)) | `allowed: ascii-printable; minlength: 12;` | — |
| 11 | FirstEnergy ([page](https://www.firstenergycorp.com/help/managing_my_account/password-change-faqs.html)) | `required: digit; required: upper; required: lower; required: [!#$%&()*,.@^]; allowed: upper, lower, digit, [!#$%&()*,.@^]; minlength: 12;` | — |
| 12 | MyDisney (Disney, Peru Spanish) ([page](https://disneyworld.disney.go.com/es-pe/faq/log-in-assistance/password-reset/)) | `required: upper, lower; required: digit; allowed: ascii-printable; minlength: 6; maxlength: 25;` | — |
| 13 | Inland Revenue myIR (New Zealand) ([page](https://www.ird.govt.nz/myir-help/logging-in/find-password)) | No rules (`found: false`, reason `NO_RULES`) | — |
| 14 | Deutsche Bahn bahn.business ([page](https://www.bahn.de/bahnbusiness/faq/wie-lang-muss-mein-passwort-sein-und-welche-zeichen-sind-erlaubt)) | `required: upper; required: lower; required: digit; required: special; allowed: ascii-printable; minlength: 12; maxlength: 128;` | — |
| 15 | Alberta Netcare ([page](https://www.albertanetcare.ca/Projects/1375.htm)) | `` allowed: upper, lower, digit, [- !"#$%&'()*+,./:;<=>?@[\^`{\|}~]]; minlength: 8; `` | — |
| 16 | myGov (Australia) ([page](https://my.gov.au/en/about/help/mygov-website/help-using-your-account/manage-sign-in-details.html)) | `required: upper, lower; required: digit; allowed: upper, lower, digit, [ !#$%&*@^]; minlength: 10; maxlength: 64;` | `required: upper, lower; required: digit; allowed: upper, lower, digit, [ !#$%&*@^]; max-consecutive: 3; minlength: 10; maxlength: 64;`<br>`required: upper, lower; required: digit; allowed: upper, lower, digit, [ !#$%&*@^]; max-consecutive: 2; minlength: 10; maxlength: 64;` |
| 17 | U.S. Bank ([page](https://it03.usbank.com/customer-service/knowledge-base/KB0069880.html)) | `` required: digit; required: upper; allowed: upper, lower, digit, [-!"#$%&'()*+,./:;<=>?@[\^_`{\|}~]]; max-consecutive: 2; minlength: 8; maxlength: 24; `` | — |
| 18 | GitHub ([page](https://docs.github.com/en/enterprise-cloud@latest/authentication/keeping-your-account-and-data-secure/creating-a-strong-password)) | `required: lower; required: digit; allowed: ascii-printable; minlength: 8;` | `allowed: ascii-printable; minlength: 15;` |
| 19 | Blizzard Battle.net ([page](https://eu.support.blizzard.com/en/article/45244)) | `required: upper; required: lower; required: digit; allowed: ascii-printable; minlength: 9;` | — |
| 20 | UFCU (University Federal Credit Union) ([page](https://ufcu.org/resources/faqs/digital-banking/detail/what-are-the-password-requirements-for-online-account-access)) | `required: upper; required: lower; required: digit; allowed: upper, lower, digit, [!#$%&()*+,./;=?@[\^_{}]]; max-consecutive: 2; minlength: 8; maxlength: 40;` | `required: upper; required: lower; required: digit; allowed: upper, lower, digit, [!#$%&()*+,./;=?@[\^_{}]]; minlength: 8; maxlength: 40;` |

## Notes for the run

- **Hard cases, as the sample came:**
  - texts 2, 6, 11, 16 and 20 list the only symbols a password may use;
  - texts 4, 9 and 15 forbid characters, so the allowed set is everything else;
  - texts 4, 8 and 15 ask for some kinds out of several, which can't be written;
  - texts 7 and 17 forbid spaces, so the allowed symbols are written out without the space;
  - texts 5, 12 and 16 ask for a letter of either case;
  - texts 8, 17 and 20 limit repeated characters;
  - text 18 gives two lengths, one of them with conditions;
  - text 13 is a password page that states no rules;
  - text 12 is in Spanish and text 14 in German.
- **Close calls:** where a text is ambiguous, the expected rules follow the plainest reading.
  - Text 4's symbol list follows "i.e.", so it reads as examples; the forbidden symbols are the rule. Its line about older systems is left out.
  - Text 11's "-" before "only" is punctuation in the sentence, and its final "." is read as one of the symbols, since its other rules end without one.
  - Text 16 forbids using "the same character repeatedly" without a number. The expected rules leave it out; a limit of 3 (from its "AAAA" example) or of 2 also counts.
  - Text 18 allows 8 characters with a number and a lowercase letter, or 15 of any kind. The expected rules take the first branch, and the second also counts. A minimum of 8 with nothing required doesn't, because it allows passwords the site refuses.
  - Text 19 says "longer than 8", so 9.
  - Text 20 forbids "repetitive characters, such as 'aaa'", which gives a limit of 2; leaving it out also counts, since the same sentence mixes in sequences.
  - If a suggestion reads a text differently but still sensibly in a way not listed here, note it in the results; it counts as a miss.
- **One account rules setting for all 20:** the suggestion's comparison with your account rules depends on the account. Run all 20 under the Keynest default rules.

## Texts from earlier runs

The 26 texts used in runs 1 and 2 are kept, with their expected rules, in [`policy-help-development-texts.json`](policy-help-development-texts.json). They may be used to develop and check the suggestion; the 20 texts above were not.
