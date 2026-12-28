# Policy help success test: the expected rules

The rules expected from each of the [20 texts](policy-help-success-texts.md) of the [policy help success test](policy-help-success-test.md) (ADR-0039 §4). Keep this page closed while you run the test by hand.

The expected rules were written by hand from each text, then put through Keynest's own Password Rules parser and writer. Each is shown in the form Keynest writes, which is what the suggestion answers. A test, `PolicyHelpSuccessTextsTest`, sends every one through the same checks a provider's answer goes through and checks it comes back unchanged, so a miss in a run is the provider's, not the test's. A suggestion matches when Keynest's answer says the same rules: the same properties and classes, in any order.

Some rules can't be written in the Password Rules language, so they're left out of the expected rules:
- "three of the four kinds of character";
- names, usernames, nicknames, email addresses, dictionary words, simple patterns, repeated groups and earlier passwords;
- a number of different characters ("more than 4 unique characters");
- Cyrillic letters and other letters outside A to Z.

A suggestion that leaves them out still matches.

| # | Site and page | Expected rules |
| --- | --- | --- |
| 1 | Community College of Allegheny County ([page](https://helpcenter.ccac.edu/password-criteria-for-a-ccac-netid-account)) | `` allowed: upper, lower, digit, [-!"#$%&'()*+/:;=?@[\^_`{\|}~]]; minlength: 15; `` |
| 2 | Access Indiana ([page](https://faqs.in.gov/hc/en-us/articles/360021114312-Why-is-the-Access-Indiana-system-not-accepting-my-password)) | `` required: lower; required: upper; required: digit; required: [-!"#$%&'()*+,./:;=?@[\^_`{\|}~]]; allowed: ascii-printable; minlength: 8; `` |
| 3 | BYOND ([page](https://byond.helpscoutdocs.com/article/1209-what-does-my-password-need-to-contain)) | `` required: upper; required: lower; required: digit; required: [-!"#$%&'()*+,./:;<=>?@[\^_`{\|}~]]; allowed: upper, lower, digit, [-!"#$%&'()*+,./:;<=>?@[\^_`{\|}~]]; minlength: 8; `` |
| 4 | Southern Utah University ([page](https://my.suu.edu/help/article/1357/password-requirements/)) | `allowed: ascii-printable; minlength: 18;` |
| 5 | Cambridge Core ([page](https://corehelp.cambridge.org/hc/en-gb/articles/17013877648018-What-are-the-password-requirements)) | `` required: upper; required: lower; required: digit; allowed: upper, lower, digit, [- !"#$'()*+,./:;>?@[\^_`{\|}~]]; minlength: 8; `` |
| 6 | LEGO account ([page](https://www.lego.com/en-ae/service/help-topics/article/what-are-the-requirements-for-an-account-password)) | `allowed: ascii-printable; minlength: 10; maxlength: 500;` |
| 7 | California Water Boards ([page](https://www2.waterboards.ca.gov/wbkey/help/article/password-requirements)) | `required: upper; required: lower; required: digit; required: special; allowed: ascii-printable; minlength: 15;` |
| 8 | AmeriCorps ([page](https://my.americorps.gov/trust/help/applicant/Password_Setup.htm)) | `required: digit; required: special; required: upper; required: lower; allowed: ascii-printable; minlength: 12;` |
| 9 | State of Utah Finance support ([page](https://financesupport.utah.gov/portal/en/kb/articles/password-requirements-28-3-2023)) | `required: upper; required: lower; required: digit; required: [#$@]; allowed: upper, lower, digit, [#$@]; minlength: 8; maxlength: 15;` |
| 10 | Jupiter Asset Management ([page](https://help.institutional.jupiteram.com/support/solutions/articles/80001153013-what-are-the-password-requirements-)) | `required: lower; required: upper; required: digit; allowed: ascii-printable; minlength: 10;` |
| 11 | NS&I ([page](https://nsandi.com/help/join-nsandi/create-password)) | `` required: digit; required: lower; required: upper; allowed: upper, lower, digit, [-!"#$%&'()*+,./:;<=>?@[\^_`{\|}~]]; minlength: 8; maxlength: 20; `` |
| 12 | American Express savings ([page](https://www.americanexpress.com/en-us/banking/online-savings/faq/password-requirements/)) | `required: upper, lower; required: digit; allowed: upper, lower, digit, [-#%&=?_]; max-consecutive: 4; minlength: 8; maxlength: 20;` |
| 13 | Purdue University ([page](https://service.purdue.edu/TDClient/32/Purdue/KB/PrintArticle?ID=335)) | `required: upper, lower; required: digit, [!#%*.?@^_]; allowed: upper, lower, digit, [!#%*.?@^_]; minlength: 8; maxlength: 15;` |
| 14 | University of Missouri System ([page](https://tdx.umsystem.edu/TDClient/36/DoIT/KB/ArticleDet?ID=357)) | `allowed: upper, lower, digit, [-!$+.=?_~]; minlength: 8; maxlength: 26;` |
| 15 | University of Texas at El Paso ([page](https://adminapps.utep.edu/changepassword)) | `` required: upper; required: lower; required: digit; required: [-!"#$%&'()*+,./:;<=>?@[\^_`{}~]]; allowed: upper, lower, digit, [-!"#$%&'()*+,./:;<=>?@[\^_`{}~]]; minlength: 8; maxlength: 20; `` |
| 16 | Darlington Borough Council ([page](https://www.darlington.gov.uk/pwa-home/change-password/)) | `required: upper; required: lower; required: digit; required: special; allowed: ascii-printable; minlength: 6;` |
| 17 | U.S. Government Publishing Office ([page](https://identity.gpo.gov/Register)) | `` required: lower; required: upper; required: digit; required: [-!#$%.^_~]; allowed: upper, lower, digit, [- !#$%+.=^_`~]; minlength: 12; maxlength: 64; `` |
| 18 | Portal das Finanças (Portugal) ([page](https://info.portaldasfinancas.gov.pt/pt/apoio_contribuinte/questoes_frequentes/pages/faqs-00067.aspx)) | `required: upper; required: lower; required: digit; required: special; allowed: ascii-printable; minlength: 8;` |
| 19 | Kraken ([page](https://support.kraken.com/pt-br/articles/201396497)) | `required: digit; required: upper, lower; required: special; allowed: ascii-printable; minlength: 12; maxlength: 128;` |
| 20 | Kathmandu ([page](https://help.kathmandu.com.au/support/solutions/articles/51000039464-resetting-your-password)) | No rules (`found: false`, reason `NO_RULES`) |

## Notes for the run

- **Hard cases on purpose:**
  - texts 1 and 14 ask for three kinds out of four;
  - texts 1, 5, 11 and 17 forbid characters, so the allowed set is everything else;
  - texts 3, 13, 15 and 17 list the symbols a password may use, and text 2 the symbols one of which is required;
  - text 4 names kinds of character only to say they aren't required;
  - text 9 names its symbols by keyboard position ("above the 2, 3, or 4 keys"), which means @, # and $;
  - text 12 sets a run limit;
  - text 13 accepts either a number or a symbol;
  - text 16 allows passwords shorter than 8 characters, so the page should warn;
  - texts 18 and 19 are in Portuguese.
- **Close calls:** where a text is ambiguous, the expected rules follow the plainest reading.
  - Text 2 requires one of its listed symbols but doesn't say which characters a password may use, so the expected rules allow any.
  - Text 3 lists the symbols a password may use, so the expected rules allow those and no space.
  - Texts 5 and 17 don't forbid spaces, so the expected rules allow them.
  - Text 18's symbols are examples ("por exemplo"), so any symbol counts.
  - Text 19 says "a letter", and the expected rules accept either case.
  - If a suggestion reads a text differently but still sensibly, note it in the results instead of counting it as a miss.
- **One account rules setting for all 20:** the suggestion's comparison with your account rules depends on the account. Run all 20 under the Keynest default rules.

## Texts retired after the stopped first run

The first live run, on December 28, 2026, stopped after texts 1 to 5, and text 18 was also tried once with its expected rules pasted in. Those six texts were replaced, so the rerun uses texts no one has seen a provider answer. The retired texts came from the State of Illinois accounts, Kaspersky, E-Verify, Brandwatch, the FFIEC Central Data Repository and TSE e-Título; they are in the history of this page.
