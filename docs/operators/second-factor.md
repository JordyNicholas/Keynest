# Two-step sign-in

Owners can turn on two-step sign-in from **Account** in Manager Web: after the password, sign-in asks for a code from an authenticator app or one of ten single-use recovery codes, or a passkey where the owner added one ([passkeys](passkeys.md)). This page is the operator side of [ADR-0029](../architecture/decisions/ADR-0029-manager-second-factor.md). The owner side is in the [account guide](../manager/account.md#two-step-sign-in).

## Settings

| Setting | Default | Effect |
| --- | --- | --- |
| `KEYNEST_SECOND_FACTOR_SETUP_ENABLED` (`keynest.second-factor.setup-enabled`) | `true` | `false` refuses new setups (`setup` and `confirm` answer `SECOND_FACTOR_UNAVAILABLE`) and Account says that turning it on is switched off on this server. Owners who already have it on keep it: sign-in still asks for their code, and they can still make new recovery codes or turn it off |

Both Compose files pass this setting. There is no setting that makes two-step sign-in required for every account (ADR-0029, D25).

## Keep the server clock right

Codes change every 30 seconds, and the API accepts the current code and the one on either side, using the API server's clock. When the server clock is more than about 30 seconds off, it starts refusing correct codes, and owners with two-step sign-in on can't sign in. Keep the host synchronized with NTP (most cloud hosts and container platforms already are). Each wrong code also counts in the owner's sign-in budget, like a wrong password ([sign-in throttling](../security/controls/login-throttling.md)).

Once signed in, wrong codes are counted per owner instead. After five in a row, on the steps that confirm reveals, add a passkey, make new recovery codes or turn two-step sign-in off, or on the [saved AI key](saved-ai-keys.md) confirmation that shares the count, those steps answer `browser_codes_closed` or `SECOND_FACTOR_CODES_CLOSED` (403) to any code. Signing in with a code or a passkey, or a passkey on one of those steps, starts the count over; a recovery code works but doesn't. A right code that was already used isn't counted. Making a run token ([ADR-0043](../architecture/decisions/ADR-0043-keynest-run.md)) shares the count as well: it answers `RUN_TOKEN_CONFIRMATION_CLOSED` (403) while the count is full, to a passkey too.

## Before owners turn it on

- **Scripts that sign in with a password stop working** for an owner who turns it on, because `POST /api/v1/auth/login` then answers with a challenge instead of a session. Scoped tokens for scripts are a later item (C8).
- **Turning it on signs out every other session of that owner.** The session that turned it on stays.
- **Backups.** The authenticator key is sealed like a vault item: with the owner's data key when the keyring is on, with the environment vault key when it is off. Back it up the same way as the vault: the database together with the state directory or the vault key. A database restored from an older backup brings back the two-step state of its time, including recovery codes used since then.
- **More than one instance.** The challenges and the last accepted code step are in the database, so any instance can finish a sign-in that another started.

## When an owner has lost the authenticator and every recovery code

The owner can't sign in, and nobody else can turn two-step sign-in off for them from Manager Web. You, as the operator, can remove it from the database. The account, its password and its Vault stay; every session of that owner is signed out, and the owner then signs in with the password alone and can turn two-step sign-in on again with a new authenticator.

Anyone who can write the database can do this, so two-step sign-in protects against a stolen or guessed password, not against a database writer ([threat model T25](../security/threat-model.md)). There is no email reset.

1. **Confirm the person's identity outside Keynest** before anything else, the way you would for any account recovery: a channel you already trust for that person, not the request itself. Someone who asks for this may be the one who stole the password.
2. **Back up the database**, as before any manual change.
3. **Run the reviewed script** for your database, from the repository root of the release you run.
4. **Check the result**, then tell the owner to sign in with their password and set up two-step sign-in again from Account. Note what you did, when and for whom in your own records: this change writes no security event.

### PostgreSQL

The [PostgreSQL script](../../apps/manager-api/src/main/resources/recovery/remove-second-factor.sql) runs in one transaction. The API may keep running: the script takes the same lock on the owner's account row as sign-in, setup and the code step. Use your usual private connection setup (a `PGSERVICE` entry, as in the [recovery runbook](database-migrations.md#restore-authority-invalidation-v9-and-later)), and give the owner's sign-in address:

```bash
PGSERVICE=keynest-recovery psql --set=ON_ERROR_STOP=1 --set=owner_email='owner@example.com' \
  --file=apps/manager-api/src/main/resources/recovery/remove-second-factor.sql
```

It deletes that owner's open challenges, recovery codes, passkeys (with their open challenges and **Passkey required**), saved AI provider keys, run tokens and second factor, then every session of that owner (bearer and browser; the browser CSRF bindings follow, and so does any email confirmation that owner had started, as with any sign-out). It refuses, and changes nothing, when:

- `owner_email` is missing;
- the address (compared without case) is not exactly one account;
- that account has no second factor, so running it twice never signs the owner out a second time.

On a refusal psql prints the reason and exits with a non-zero status. Success prints `COMMIT` and the number of rows each delete removed.

### H2

The default H2 database is in memory: a restart empties it, accounts included, so there is nothing to remove. For an H2 file database, **stop the API first** (an H2 file takes one writer), open the database with H2's Shell tool (`org.h2.tools.Shell` from the H2 jar the API uses), and run:

```sql
SET @owner_email = 'owner@example.com';
RUNSCRIPT FROM 'apps/manager-api/src/main/resources/recovery/remove-second-factor-h2.sql';
SELECT (SELECT COUNT(*) FROM users WHERE LOWER(email) = LOWER(@owner_email)) AS accounts, (SELECT COUNT(*) FROM account_second_factor f JOIN users u ON u.id = f.owner_id WHERE LOWER(u.email) = LOWER(@owner_email)) AS second_factor_rows;
```

The [H2 script](../../apps/manager-api/src/main/resources/recovery/remove-second-factor-h2.sql) deletes the same rows. It is safe to run again, but an address that matches no account changes nothing without an error, so check the last query: it must show `1` account and `0` second-factor rows. Then start the API.

Both scripts are tested on every change: the H2 one in the Manager test suite, the PostgreSQL one through psql in CI, including the refusals and that another owner's rows are untouched.
