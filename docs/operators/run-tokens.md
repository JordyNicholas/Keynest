# Run tokens

With this feature on, owners can make tokens that let a script or CI job read a few chosen Vault secrets through [`keynest run`](../manager/keynest-run.md). This page is the operator side of [ADR-0043](../architecture/decisions/ADR-0043-keynest-run.md); see also the [API reference](../api/README.md#run-tokens).

**What you take on.** Whoever has a token can read the items it covers, from anywhere, without a password or a code, until it expires or is revoked. A token covers 1 to 25 items for 1, 7, 30 or 90 days, and an owner can have 20. It can't change, list or export anything.

## Turn it on

| Setting | Default | Effect |
| --- | --- | --- |
| `KEYNEST_RUN_TOKENS_ENABLED` (`keynest.run-tokens.enabled`) | `false` | Owners may make run tokens, and `keynest run` can use them |

It is read at start. It also needs [browser sessions](browser-sessions.md), because tokens are made there. The Compose files don't forward it, so add it to your own configuration.

Making a token is refused while the key that would protect its details isn't fit for it: while `KEYNEST_VAULT_KEY_HEX` is the public demo key, or while the [keyring](keyring.md) is on but new data isn't written under data keys yet. If you turn the keyring on later, tokens made before stop working and are deleted within about an hour.

**Your proxy** has to pass `POST /api/v1/run/secrets` with its `Authorization` header, and must not cache it. `keynest` doesn't follow redirects, so `KEYNEST_URL` has to be the final address.

**Limits.** Using a token counts toward the [rate limit](../security/controls/availability.md) of its address, and separately toward one for the token itself, across all addresses. Both are 30 a minute by default. Many jobs behind one address share the first.

## When tokens end

- **They expire.** An hourly job then deletes them.
- **Their owner revokes them,** changes their password, signs out all devices, turns on two-step sign-in or turns on **Passkey required**.
- **You remove an owner's second factor** with one of the [scripts](second-factor.md), which also ends that owner's sessions.
- **You run the keyring's [compromise procedure](keyring.md),** which deletes all of them.
- **The keyring can't open them any more,** because their data key is gone.
- **The owner's account is deleted.**

**Turning the switch off** and restarting stops every token. Turned on again, those that haven't expired work again. Owners can list and revoke theirs all the while.

To end every token for good, stop Manager and run:

```sql
DELETE FROM run_tokens;
```

## The record

Each creation, revocation and use has a [security event](../security/events.md) with the outcome, the owner and the token's ID, never the token, its name, a variable name, an item or a secret. If the event can't be saved, no token is made and no secret is handed out. Deletions by the hourly job, a key rotation, the compromise procedure and the scripts write no event.

## Backups and going back a release

- **`.keynest` exports** never contain tokens.
- **Database backups** contain them, including ones revoked since. The recovery script that the [restore guide](database-migrations.md) requires deletes all of them; on H2 run the statement above.
- **Going back to a release before V34:** delete the tokens first, as the [migration guide](database-migrations.md#going-back-to-a-release-before-v34) says. Otherwise they work again after the next upgrade.
- **More than one instance:** tokens are in the database, so any instance can use them. This needs the keyring [off](multi-instance.md).
