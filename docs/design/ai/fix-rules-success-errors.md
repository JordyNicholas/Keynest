# Fix-rules success test: the 20 errors

The errors of the [fix-rules success test](fix-rules-success-test.md) ([ADR-0046 §6](../../architecture/decisions/ADR-0046-fix-refused-rules.md#6-the-success-test)), one per block so each can be copied alone. The rules expected from each are on a [separate page](fix-rules-success-answers.md), so a run never copies them with the error. The [script](fix-rules-success-test.md#run-it) reads the same errors from [`fix-rules-success-errors.json`](fix-rules-success-errors.json).

Fifteen come from websites, or from software that websites and administrators use. They were collected on January 2, 2027, mostly from pages that quote them, such as bug reports, forums and support articles. They came through a page-reading tool, so a quote mark may differ slightly from the original; the text here is the test's input. Errors 13 and 14 are the lists that the page shows beside the field rather than messages after a refusal; people paste those too. Where the original has a place for a number or a sample, such as DokuWiki's `%d`, one was filled in. The other five were written for the test, to cover symbols, languages and traps that the collected ones lack. Five errors aren't in English.

## Error 1

[Roll20](https://dumbpasswordrules.com/sites-list/), English.

```text
Your new password must be at least 4 characters long and no longer than 40 characters. Your password was not changed.
```

## Error 2

[Mvelopes](https://www.hanselman.com/blog/password-should-not-contain-any-special-characters-symbols-or-spaces), English.

```text
Please enter a valid Password (Password should not contain any special characters, symbols or spaces).
```

## Error 3

[Dell Avamar](https://www.dell.com/support/kbdoc/en-ls/000039079/some-special-characters-cannot-be-used-for-mcuser-password), English.

```text
ERROR: Avamar Server password may contain only these characters:A-Z, a-z, 0-9, _, -, .
```

## Error 4

[Red Hat CloudForms](https://bugzilla.redhat.com/show_bug.cgi?id=1454812), English.

```text
'Customize/Password' must be correctly formatted. The password must be 12-72 characters, contain at least one lowercase English character, one uppercase English character, and one number.
```

## Error 5

[Microsoft Azure](https://bugzilla.redhat.com/show_bug.cgi?id=1454812), English.

```text
The supplied password must be between 8-123 characters long and must satisfy at least 3 of password complexity requirements from the following: 1) Contains an uppercase character 2) Contains a lowercase character 3) Contains a numeric digit 4) Contains a special character.
```

## Error 6

[SAP S/4HANA](https://developer.sailpoint.com/discuss/t/sap-s-4hana-create-account-failure-password-cannot-start-with-or/211321.md), English.

```text
New password cannot begin with '?' or '!'
```

## Error 7

[DNN (Evoq)](https://dnnsupport.dnnsoftware.com/article/53537-using-special-characters-in-passwords-are-not-accepted), English.

```text
Your new password was not accepted for security reasons. Please enter a password that you haven't used before and is long and complex enough to meet the site's password complexity requirements.
```

## Error 8

[akkudoktor.net](https://akkudoktor.net/t/neuregistrierung-im-forum-fehlermeldung-passwortlange/19213.md), German.

```text
das Passwort muss zwischen 6 und 20 Zeichen lang sein
```

## Error 9

[Movistar (Spain)](https://comunidad.movistar.es/discussions/soporte-fibra-optica/no-me-acepta-ninguna-contrase%C3%B1a-la-app/4922242/replies/4922245), Spanish.

```text
La contraseña introducida no cumple con los requisitos mínimos de seguridad. Por favor introduce una diferente.
```

## Error 10

[DokuWiki password policy plugin](https://translate.dokuwiki.org/translate/plugin/passpolicy?lang=pt-br), Brazilian Portuguese.

```text
Sua senha precisa ter pelo menos 12 caracteres.
```

## Error 11

[Gmail for mobile (Java version)](https://www.hanselman.com/blog/password-should-not-contain-any-special-characters-symbols-or-spaces), English.

```text
Your password cannot contain any spaces.
```

## Error 12

[A site in the dumb password rules list](https://github.com/reductor/dumb-password-rules), English.

```text
Invalid characters, allowed are: A-Z a-z 0-9 ä ö ü ß Ä Ö Ü ^ ! $ % / ( ) = ? + # - . , ; : ~ * @ [ ] { } _ ° §
```

## Error 13

[Auth0](https://auth0.com/docs/customize/internationalization-and-localization/password-options-translation), English.

```text
No more than 2 identical characters in a row (such as, "aaa" not allowed)
```

## Error 14

[Indiana Uplink](https://uplink.in.gov/CSS/CSSResetPassword.htm), English.

```text
Must be at least 8 characters. May not be the same as your username or contain your username. Must contain at least one lower case letter, one upper case letter, one number and one special character. The special character cannot be the first character in the password. The following characters may be used as a special character: ! @ # $ % ^ * . _ May not be the same as any of the 5 previous passwords used
```

## Error 15

[Arlo](https://dumbpasswordrules.com/sites-list/), English.

```text
Your password contains characters not listed. Therefore, they do not match.
```

## Error 16

Written for the test, Brazilian Portuguese.

```text
Senha inválida. Use de 6 a 12 caracteres, somente letras e números, com pelo menos um número.
```

## Error 17

Written for the test, French.

```text
Mot de passe refusé : il ne peut pas dépasser 24 caractères et doit contenir au moins un chiffre ou un caractère spécial.
```

## Error 18

Written for the test, English.

```text
That password is too long. You entered 31 characters and the limit is 28.
```

## Error 19

Written for the test, English.

```text
We couldn't save your new password. These characters aren't supported: " ' < > & \ and spaces.
```

## Error 20

Written for the test, English.

```text
Choose another password. It needs at least one letter and one number, and the same character can't appear three times in a row.
```
