# Common passwords file

[ADR-0030](../architecture/decisions/ADR-0030-policy-interoperability.md) §5 and §9 question 3. An operator can give Keynest a file of common passwords. Accounts on the **Length and blocklist** preset then refuse any password on that list, as NIST SP 800-63B asks of a blocklist. Keynest ships no list of its own and never calls a breach service.

## Turning it on

Set `KEYNEST_COMMON_PASSWORDS_FILE` (the property `keynest.password-policy.common-passwords-file`) to the path of a text file the API can read, and restart the API. Leave it blank, the default, for no list.

The file:

- is UTF-8 text with one password per line (`\n` or `\r\n` line ends, an optional byte order mark);
- is matched against whole passwords, ignoring case: `Password123` on the list refuses `PASSWORD123` and `password123`, but not `password1234`;
- can hold up to 1,000,000 entries and up to 128 MB. Empty lines are skipped, and so are lines longer than 128 characters, because the preset allows nothing longer; the start log counts them. Every other character counts, spaces included, so trim stray spaces from the file;
- is compared as written: Keynest does not normalise Unicode, so a list saved in decomposed form (NFD) does not match passwords typed in composed form (NFC). Keep the file in NFC, which most tools write.

The API reads the file once, at start. To change the list, replace the file and restart. A file that is set but missing, not a regular file, unreadable, not UTF-8, larger than 128 MB, longer than 1,000,000 entries or without a single usable entry stops the start, so a list never seems to be in force when it is not. The start log gives only the counts, never an entry.

The file holds no secret, so it needs no special permissions, but keep it out of reach of anyone who should not change it: whoever can edit it can make the preset refuse or allow passwords. It is not read from the state directory, so it works with the keyring off too.

**Docker.** The API container's root file system is read-only. Mount the file read-only and point the setting at it, for example in a `docker-compose.override.yml` next to `deploy/docker-compose.yml` (the hosted file names the service the same way):

```yaml
services:
  manager-api:
    environment:
      KEYNEST_COMMON_PASSWORDS_FILE: /etc/keynest/common-passwords.txt
    volumes:
      - ./common-passwords.txt:/etc/keynest/common-passwords.txt:ro
```

## What it does

- **Which accounts.** Only accounts on the **Length and blocklist** preset. The Keynest default and custom account rules do not use it. A Vault item that follows a website's own rules ([site rules](site-rules.md)) uses the list when its account is on the preset: no website's rules say anything about common passwords, so the account's list still holds, as its blocked strings do.
- **Where.** Every server check under the preset: **Check password policy** in Tools, saving or rotating a Vault item, generating one, and the Password health report, which lists saved passwords that are on the list. The violation code is `password.common`. The browser's live check cannot see the list, so a listed password shows as refused only when the server checks it.
- **Memory.** Each entry is kept only as the first 8 bytes of the SHA-256 of its lower-case form, sorted, so a full list takes about 8 MB and no entry text stays in memory. Two different passwords could share those 8 bytes, which would refuse an unlisted password; with a million entries the chance for any one password is about one in 18 million million.

## Where a list can come from

Choose a list you are allowed to use, of passwords people actually pick, for example one built from passwords exposed in public breaches. Lists from different sources differ a lot in size and quality; a list of the most common hundred thousand catches most guesses an attacker would try first. Keynest does not check the list's source.

## Rollback

Clear the setting and restart. Nothing is stored about the list, and passwords saved while it was on stay as they are.
