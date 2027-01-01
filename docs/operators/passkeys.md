# Passkeys

Owners with [two-step sign-in](second-factor.md) on can add passkeys from **Account** in Manager Web and use one instead of an authenticator code: to finish signing in, to unlock reveals, for new recovery codes and to turn two-step sign-in off. An opt-in **Passkey required** switch then stops authenticator codes on every route, so a fake site that collects the password and a code can no longer sign in. This page is the operator side of [ADR-0034](../architecture/decisions/ADR-0034-passkeys.md). The owner side is in the [account guide](../manager/account.md#passkeys).

## When passkeys are on

Passkeys need nothing turned on beyond what a browser-session installation already has. They work when:

- browser sessions are on ([browser sessions](browser-sessions.md)), and
- `KEYNEST_BROWSER_ORIGIN` is an `https` address whose host is a name, not an IP address.

Otherwise passkeys are off: the passkey routes answer `404` and Manager Web doesn't show the Passkeys section. The API logs a warning if `KEYNEST_PASSKEY_RP_ID` is set while browser sessions or the origin are missing, or if the origin is an IP address; setting `KEYNEST_PASSKEY_RP_ID` with an IP address origin stops the start. The bearer routes (`/api/v1/auth/login` and scripts) never take a passkey.

## Settings

| Setting | Default | Effect |
| --- | --- | --- |
| `KEYNEST_PASSKEY_RP_ID` (`keynest.passkey.rp-id`) | blank | The passkeys' relying party ID. Blank uses the host of `KEYNEST_BROWSER_ORIGIN`. It may instead name a parent domain of that host with at least two labels, in lower case (for `https://keynest.example.com`, `example.com`), for an installation that may move between subdomains. Anything else stops the start. |

Both Compose files pass this setting. Only the exact `KEYNEST_BROWSER_ORIGIN` is ever accepted as the passkey's origin, even with a parent-domain RP ID: no other subdomain can use the passkeys. Browsers themselves refuse a public suffix such as `co.uk`, so no passkey can be made there.

## Before you move an installation

Each passkey is bound by the owner's device to its RP ID. **Changing `KEYNEST_BROWSER_ORIGIN` to another host, or changing `KEYNEST_PASSKEY_RP_ID`, makes every existing passkey unusable.** Owners then sign in with an authenticator code, or with a recovery code if they turned **Passkey required** on, and add new passkeys at the new address.

Before the move, ask owners who use passkeys to:

1. turn **Passkey required** off, or check that they still have recovery codes, and
2. after the move, remove the old passkeys from Account and add new ones.

If you expect to move between subdomains of one domain, set `KEYNEST_PASSKEY_RP_ID` to that domain from the start; then moving between its subdomains keeps the passkeys working.

If passkeys become off (browser sessions off, no `KEYNEST_BROWSER_ORIGIN`, or an origin that is an IP address), **Passkey required** is no longer enforced, so no owner is locked out by a configuration change: codes work again. At startup the API logs how many accounts have the switch on in that case. Turning passkeys back on enforces it again.

## Before owners use them

- **Scripts that sign in with a password and a code stop working** for an owner who turns **Passkey required** on, because the bearer sign-in then takes only a recovery code. Scoped tokens for scripts are a later item (C8).
- **Turning Passkey required on signs out every other session of that owner.** Adding a passkey doesn't.
- **Recovery codes keep working** with the switch on, as the way back when every passkey is lost. A fake site could still ask for one. Every use of one is listed in the owner's Recent activity.
- **Backups.** Passkeys are public keys, so they are stored as they are, not sealed. They are in the database and are backed up and restored with it, not with a Vault export. A database restored from an older backup brings back the passkeys and the switch of its time.
- **More than one instance.** Passkey challenges are in the database, so any instance can finish a ceremony that another started.

## When an owner has lost every passkey and every recovery code

The owner can still sign in with an authenticator code unless **Passkey required** is on. If it is on and every passkey and recovery code is gone, use the same [recovery script](second-factor.md#when-an-owner-has-lost-the-authenticator-and-every-recovery-code) as for a lost authenticator: it removes the owner's second factor together with the passkeys, their open challenges and the switch, after you confirm the person's identity outside Keynest.

## Rollback

Releases before passkeys ignore the passkey tables (`account_passkeys`, `passkey_ceremonies`, `account_passkey_handles`) and the `passkey_required` column, which migration `V29` added:

- an owner with passkeys signs in with an authenticator code or a recovery code; two-step sign-in stays on, so the password alone never signs in;
- **Passkey required is not enforced**, so those accounts lose their protection against phishing until this release is back;
- if an owner turns two-step sign-in off under the older release, their passkeys stay in the database; when this release returns they count for nothing and its cleanup removes them, also if the owner turned two-step sign-in on again under the older release: only passkeys added since it was last turned on count. A passkey added before the December 31, 2026 fixes, while the server's clock was set back to before that time, doesn't count either; its owner adds it again.

Moving back to this release needs nothing: the passkeys and the switch apply again.

## Events

Passkey use and changes are security events: `AUTH_SECOND_FACTOR_PASSKEY` (a sign-in finished with a passkey), `BROWSER_UNLOCK_PASSKEY` and `BROWSER_UNLOCK_RECOVERY_CODE` (reveals unlocked), `PASSKEY_CHECK`, `PASSKEY_OPTIONS`, `PASSKEY_ADD`, `PASSKEY_RENAME`, `PASSKEY_REMOVE`, `PASSKEY_REQUIRED_ON`, `PASSKEY_REQUIRED_OFF` and `PASSKEY_COUNTER_REFUSED`. The last one means a passkey's signature counter did not move forward, which can mean a cloned security key; the sign-in or step was refused. They carry the outcome, and the account for signed-in requests only (sign-in events don't name one yet), never a key, credential ID or challenge ([security events](../security/events.md)).

## Browsers

Chrome and Firefox are checked in CI with a virtual authenticator on every change to the session code or Manager Web: adding a passkey, signing in and unlocking reveals with it, **Passkey required**, a recovery code, and removing it. Safari has no virtual authenticator for testing, so passkeys in Safari are **untested** until someone checks them by hand on a Mac.
