# Saved AI provider keys

With this feature on, an owner can save their own key for an AI provider in Keynest instead of pasting it for every request. This page is the operator side of [ADR-0041](../architecture/decisions/ADR-0041-saved-ai-keys.md); see also the [API reference](../api/saved-ai-keys.md) and the [account guide](../manager/account.md#saved-ai-keys).

**What you take on.** Whoever controls the server or its process can use or read saved keys for as long as they are saved, as they already can the Vault. A key pasted for one request is exposed only while that request runs. A copy of the database without the vault keys doesn't reveal a saved key.

## Turn it on

| Setting | Default | Effect |
| --- | --- | --- |
| `KEYNEST_AI_SAVED_KEYS_ENABLED` (`keynest.ai.saved-keys-enabled`) | `false` | Owners with two-step sign-in on may save, confirm and use their keys |

It also needs:

- `KEYNEST_AI_ENABLED=true` and at least one provider ([settings](../api/policy-explanations.md#configuration-and-limits));
- [browser sessions](browser-sessions.md), because a bearer session can't save or use a key.

The Compose files don't forward AI settings, so add them to your own configuration.

**Keys for [a server of your own](ai-own-server.md)** set to `KEY=user` can be saved too. Keynest can't check them first, and can't check a Z.ai key either. A key belongs to one address and model, so after you change either, it is no longer used.

### Before you turn it on

Saving is refused while the key that would protect it isn't fit for it:

- **`AI_KEY_DEMO_KEY`:** the keyring is off and `KEYNEST_VAULT_KEY_HEX` is the public demo key. Set a key of your own.
- **`AI_KEY_CUSTODY_NOT_READY`:** the keyring is on, but new data isn't written under data keys yet ([keyring](keyring.md)).

If you turn the keyring on later, keys saved before are no longer used and are deleted within about an hour. Their owners save them again.

## When keys are deleted

Keynest deletes a saved key by itself when:

- **Two-step sign-in is turned off** by its owner, or you run a script that removes the second factor.
- **It hasn't been used for 90 days,** counted from saving if it never was.
- **The keyring is on, and the key isn't under one of its owner's data keys:** it was saved while the keyring was off, or its data key is gone after going back a release.
- **A keyring rotation finds it damaged.**
- **You run the keyring's [compromise procedure](keyring.md),** which deletes all of them.
- **Its owner's account is deleted.**

An hourly job deletes unused keys and keys without a data key, and logs how many, without owners. A rotation and the compromise procedure log their own numbers. The other cases log none.

**Turning the switch off** stops saving and using at once. Owners can still list and remove their keys. The hourly job keeps running, so keys nobody can use any more are gone after 90 days at most.

**With the keyring off, changing `KEYNEST_VAULT_KEY_HEX`** makes saved keys unreadable, as it does the Vault. They stay listed until they are removed or 90 days pass, and using one answers `AI_SAVED_KEY_UNAVAILABLE`. Owners can save their key again.

## After an incident

Keynest can't revoke a key at the provider. If the vault keys, the state directory or the server may have been copied, tell the owners who saved a key to revoke it at that provider. To delete every saved key at once, stop Manager and run:

```sql
DELETE FROM account_ai_keys;
```

## Backups and going back a release

- **`.keynest` exports** never contain saved keys.
- **Database backups** contain them, sealed, including keys removed since. The recovery script that the [restore guide](database-migrations.md) requires deletes all of them, so nothing an owner removed comes back; on H2 run the statement above.
- **Going back to a release before V33:** delete the saved keys first, as the [migration guide](database-migrations.md#going-back-to-a-release-before-v33) says.
- **More than one instance:** keys and confirmations are in the database, so any instance can use them. The AI request limits are counted per instance.

## If an owner can't confirm any more

Five wrong passwords, codes or passkeys close the confirmation for that owner, in every session. Wrong codes on the other steps that ask a signed-in owner for one count too, and those steps then refuse codes as well ([two-step sign-in](second-factor.md)). A session confirmed before keeps its confirmation. Signing out, then in again with an authenticator code or a passkey, opens it; signing in with a recovery code doesn't. **Use another key once** works all the while.
