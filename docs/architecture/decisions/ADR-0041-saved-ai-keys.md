# ADR 0041 — An owner's AI provider key, saved and confirmed once per session

## Status

**Accepted** — December 28, 2026 (America/Sao_Paulo; #605, owner decision D41). It amends [ADR-0010](ADR-0010-ephemeral-byok-policy-explanation.md), [ADR-0019](ADR-0019-ai-egress-boundaries.md), [ADR-0038](ADR-0038-ai-plan.md), [ADR-0039](ADR-0039-policy-help.md) and [ADR-0040](ADR-0040-gemini-provider.md) as §2 says once built, and adds two passkey purposes to [ADR-0034](ADR-0034-passkeys.md) §5. It is a new feature and a security update, so each build step needs the owner's yes before it merges. It waited for the [policy help success test](../../design/ai/policy-help-success-test.md), because ADR-0038 stops the AI plan if that fails. The last try (D40) passed on December 31, 2026, with 16 of 20 texts, exactly the bar. **Built** in the three steps of the build order: the API (#613, migration V33), Manager Web (#614), and the guides ([operator page](../../operators/saved-ai-keys.md), [API reference](../../api/saved-ai-keys.md)). Some provider answers are still unverified (§4).

The owner asked for it while running that test: a Google key used in one AI form was asked for again in the other. The owner's words, December 28: "the API Key should be defined per user … we should store it on the server using cryptography", then "What if we added a OAuth layer or a 2FA key per session … So whenever a user attempts to use it, we ask him to validate before in another device." Asked whether to design an encrypted key with one confirmation per session, required two-step sign-in and no OAuth, the owner answered: "Yes, write the design".

**Owner decision, December 28, 2026 (D41).** The maintainer summarized the design with its main cost, that whoever controls the server could use a key for as long as it is saved, suggested accepting it with the suggestions at the end, and said that nothing is built until the test passes and that each step needs the owner's yes. The owner answered: "Accept the design".

**Amended by [ADR-0042](ADR-0042-any-ai-provider.md) (owner decision D42, December 31, 2026), step 2.** The key check of §4 has one address per listed provider. For Anthropic it is `GET https://api.anthropic.com/v1/models/{model}` with the key in `x-api-key`: 200 accepts the key, 401 refuses it, and anything else saves it unchecked. **Step 3:** Mistral, Groq, Kimi and DeepSeek are asked for their list of models, and OpenRouter for the key's own details, because a model's name can hold a `/`. Only the status is read. **Step 4:** a server the operator added isn't asked, so its key is saved unchecked. With keys, its ID holds a digest of its address and model, so a key saved for one can't be opened for another. No key can be saved for a server that needs none. **Step 5:** Grok, Together AI, Fireworks AI and Cerebras are asked for their list of models. A 400 from Grok refuses the key, because its page gives that answer for a wrong one. Z.ai documents no address for it, so it isn't asked, and its key is saved unchecked. `checksKey` tells Manager Web which providers are asked, so it never says that it is checking a key when it isn't.

**Amended by [ADR-0043](ADR-0043-keynest-run.md) (owner decision D43, December 31, 2026).** The count of five wrong answers in §5 is shared with making a run token, so wrong answers in either place close both.

## Context

- **Today a key is used once.** Both AI forms send it in `X-Keynest-AI-Key` for one request and clear it. The server holds it in `ProviderCredential` for that request. Nothing is saved, so the owner pastes it every time, through the clipboard.
- **The rules forbid saving it** (§2 lists them). The [roadmap](../../contributing/project/roadmap.md) asks for "encrypted custody, rotation, deletion, no-readback and logging protections in a separate security-reviewed ADR; ephemeral stays default".
- **Keynest already keeps one secret like this.** The authenticator secret of two-step sign-in (ADR-0029 §4) is sealed with Seal v2 under the owner's data key, or the environment key with the keyring off, with an AAD that binds the owner and a row version (`SecondFactorSecrets`). A saved AI key follows the same pattern with no new cryptography.
- **A provider key can cost money, and it can be replaced.** The owner can revoke it at the provider and paste a new one. So where a failure forces a choice, this design loses the saved key rather than weakens a check or blocks the Vault.

## Decision

### 1. What the owner gets

- **One saved key per owner and provider,** under **Account settings → AI settings**: save, replace, remove. The page shows the provider, when the key was saved and last used, and about how many times saved keys were used in the last 7 days, for all providers together. It never shows the key or any part of it again.
- **Saving needs two-step sign-in on**, the account password, and an authenticator code or a passkey.
- **One confirmation per browser session.** The first use of the saved key in a session asks for an authenticator code or a passkey, which can be on another device. After that, both AI forms use the key without asking, up to the limits in §5.
- **"Use a key once" stays** in both forms, for everyone, exactly as today. It is the only way without two-step sign-in.

### 2. What is amended, and what stands

| Rule today | Amendment |
| --- | --- |
| ADR-0010: the key is for "one invocation", "only in request-scoped memory", never "in a database"; "no persistence/readback/delete-key endpoint"; the ADR "does not authorize provider-key persistence" | One exception: the owner's own key, saved on their request and sealed as in §3, with a remove route and still no readback |
| ADR-0010, extended by ADR-0039: the request holds only its two registered fields | One optional field, `savedKey` (§5) |
| ADR-0010 and ADR-0040: one fixed address per provider, and the key given per request | One more fixed address per provider, for the check in §4; a saved key may stand in for the one given per request |
| ADR-0019: no server persistence and no cross-request reuse; the credential table's "Per-invocation provider credential" | The same exception: the saved key serves later requests of that owner to that provider only |
| ADR-0019's credential table: vault encryption keys are for "never AI payloads or AI credential storage" | The owner's data key, or the environment vault key with the keyring off, may also seal that owner's saved provider key, inside the same server process. A vault key is still never sent to a provider, put in a prompt or used as an AI credential |
| ADR-0019: "Persistent BYOK keys … are deferred pending custody, retention and tenant-isolation ADRs" | This ADR: custody and isolation in §3, retention in §4 |
| ADR-0038: the owner's own key "for one request", and "Stored provider keys" as separate work | This ADR is that work |

**Still forbidden:** a server-wide or shared key; the key in browser storage, a URL, a cookie, a log, a trace, a security event, an error, a support bundle, a prompt or a model's answer; reading it back; sending it to another provider; checking it in the background; automatic retries beyond the one more attempt that [ADR-0039 §7](ADR-0039-policy-help.md#7-the-second-try-d40-december-28-2026) (D40) sets for a request the provider didn't handle. Agent access and `keynest run` (ADR-0038) may not use a saved key; that would need its own decision.

### 3. Custody

- **Table `account_ai_keys`** (migration V33, or the next free number): owner, provider ID, a random key ID made at each save, `sealed_key`, `row_version`, the confirmation time of the second factor it was saved under, `saved_at`, `last_used_at` and `refused_at`. The primary key is the owner and the provider. If an account row is deleted, its rows go with it (`ON DELETE CASCADE`).
- **Sealing.** Always Seal v2, with the key `VaultKeys` picks for the owner, counted like any other encryption, under this AAD:

  ```
  "keynest:ai-provider-key:v1" || ownerId (16) || keyId (16) || rowVersion (8, BE) || providerId (ASCII)
  ```

  The domain keeps it apart from items, metadata and authenticator secrets. An envelope copied to another owner, provider, save or version fails to open. In particular, a database writer can't make Keynest send a Google key to OpenAI.
- **Isolation between owners.** Every read names the signed-in owner, taken from the session and never from the request. With the keyring on, each owner's key is under their own data key.
- **Opening.** The key is opened only after every check in §5 and after admission, straight into a `ProviderCredential`, whose buffer is cleared after the call. It is never cached. Copies that the Java runtime or HTTP client makes can't be reliably erased, as ADR-0010 already says.
- **Only under a data key when the keyring is on.** Saving is refused until the installation writes with data keys, and a row that names no data key of its owner is never opened and is deleted by the cleanup job. So a saved key never needs the legacy key, and it stays out of the counts that decide whether Keynest may start. Turning the keyring on later therefore drops keys saved with it off.
- **Data key rotation.** The background reseal moves saved keys too, one row per transaction under the owner lock, with a new `row_version`, and a retiring data key is kept while any saved key uses it. If a row fails authentication under a data key that did unwrap, the reseal deletes it; one that doesn't parse names no data key, and the hourly cleanup deletes it. Any other failure keeps the row, because an operator may be able to repair the keyring. Until then, using the key is refused with no provider call, and the forms say "Keynest can't open your saved key right now. Use another key once, or save it again."
- **Master key rotation and unlock at startup** need nothing new: they work on data keys and the keyring file.
- **The compromise procedure deletes every saved key** in the start that confirms it. It assumes a leak, so moving the keys would only make a leaked key look safe. The deletion is in the transaction that retires the data keys, before the new keyring file is written, so a start that fails halfway can't leave them behind. The operator page tells owners to revoke theirs at the provider.
- **The public demo key.** Saving is refused while the key that would seal the saved key, or the master key that wraps it, is the public demo key.
- **Keyring off,** as on the test site: the key is sealed under `KEYNEST_VAULT_KEY_HEX`, like the passwords there.

### 4. Saving, checking, replacing, removing

**Save or replace** happens in this order, in a browser session:

1. **Prove.** The confirmation route (§5) takes the password together with a code or passkey, and allows saving in that session for 5 minutes.
2. **Check.** `POST /api/v1/account/ai-keys` takes `{"providerId"}` and the key in `X-Keynest-AI-Key`. Without step 1 it is refused with no provider call. Otherwise Keynest makes one read-only call to the chosen provider, never retried, under the existing transport limits and AI request limits: `GET https://generativelanguage.googleapis.com/v1beta/models/{model}` with `x-goog-api-key`, or `GET https://api.openai.com/v1/models/{model}` with `Authorization`. It sends the key and the operator's model name, nothing else, and asks for no generated text.
3. **Store.** In one transaction under the owner lock, the session, the proof and the active second factor are checked again, and the key is sealed. A mistyped key can be corrected within the 5 minutes without a new code.

| The provider's answer to the check | What happens |
| --- | --- |
| Success | Saved |
| It refuses the key: Google 401, 403 or `API_KEY_INVALID`, or OpenAI 401 | Not saved: "Google Gemini did not accept this key." |
| Anything else: OpenAI 403 or 404, 429, a timeout, an outage | Saved, with "Keynest couldn't check this key. You'll know when you first use it." |

A restricted OpenAI key may be allowed to generate text but not to read model details, so a 403 there doesn't prove that the key is bad. How both providers answer this call for good, bad and restricted keys was **[needs verification]**. Checked on December 31, 2026 (#613, one request to Google with a made-up key): Google answers an invalid key with 400 and `API_KEY_INVALID`, as the table expects. The same day the owner saved a working Gemini key on the test deployment: Manager Web said that Google accepted it, and two policy explanations with the saved key then succeeded at the first attempt. **Still unverified:** Google's answer to a restricted key, and all of OpenAI's, which stay so until someone supplies an OpenAI key; the API reference says so. A successful check doesn't prove that the key has quota left.

**Later refusals.** When a provider refuses the saved key during a request, the request fails as today, `refused_at` is set, and both forms and Account say "Google Gemini refused your saved key on December 30. Replace it, or use another key once." The key isn't deleted, because a restriction or billing change at the provider can be undone. A later success clears the mark. Both marks are written only if the row still has the key ID that was used, so a slow request can't mark a key saved since. Keynest never tries a refused key again by itself.

**Remove,** `POST /api/v1/account/ai-keys/{providerId}/remove`: needs the session and a confirmation in the page, no password, because removing only reduces risk. With no key saved for that provider it answers `404 AI_SAVED_KEY_MISSING`, so that Recent activity never shows a removal that didn't happen; the page treats that as already removed. Listing and removing work whatever the AI switches or models are, and with a bearer session too. A request already sent to the provider may still finish, within 15 seconds. Older database backups still hold the sealed key, so the page says: "To make this key useless everywhere, also revoke it at Google."

**Retention.** A key that hasn't been used for 90 days, counted from saving if it never was, is deleted by the cleanup job.

**Two-step sign-in off deletes the owner's saved keys,** and the dialog says so first. The two `remove-second-factor` recovery scripts delete them too. A saved key works only while the second factor it was saved under is still the active one, so turning two-step off and on again never revives it.

### 5. Confirming a session

`POST /api/v1/account/ai-keys/confirm`, browser sessions only, takes an authenticator code or a passkey made for this step, and the password as well when the owner is about to save. Recovery codes aren't taken. With **Passkey required** on, neither are authenticator codes. For using a key, it answers `409` without checking anything when none is saved.

- **Why it is separate from sign-in.** A stolen session was already signed in with two-step, so it needs a new proof.
- **The session is replaced.** A right answer issues a new session cookie and CSRF value and deletes the old session, as a password change does today, but only for this browser. The start time is kept, so the total lifetime doesn't restart. The session's counted reveals move to the new session in the same transaction, under the row lock that a reveal takes, because deleting the old session would delete them and allow 10 more. Open passkey challenges of the old session are deleted. A copy of the cookie stolen before the confirmation stops working instead of gaining the key. A copy stolen after it can use the key until the confirmation ends.
- **What it covers.** A confirmation with the password allows saving for 5 minutes and using the key, so the first use after saving doesn't ask again. A later one without the password leaves what remains of the 5 minutes as it is.
- **How long it lasts:** until the session ends, 12 hours from the confirmation, or 50 uses, whichever comes first. A use is counted in the database before the provider call, so parallel requests can't exceed it. A request that ADR-0039 §7 lets Keynest send a second time counts as one use. The 12 hours hold even where the operator allows longer sessions. Signing out, a password change, turning two-step off, adding or removing a passkey, new recovery codes and switching **Passkey required** end the confirmations of all the owner's sessions in the same transaction.
- **Guessing.** Five wrong answers close the route for that owner, in every session, for saving and using alike. A wrong password, code or passkey each counts as one, and is committed before the refusal goes out. The count is kept per owner because a session can be replaced without a second factor: a password change needs only the password and issues a new session. So a password change, a new session or the end of a confirmation keeps the count, and only a right code or passkey clears it, here or at sign-in. The way back is to sign in again with two-step. The cost: someone with a stolen session can close the route for the owner until then. Since the later fixes in ADR-0034 the count is shared with the authenticator codes of the other account steps, so five wrong answers here close codes there too. The owner's way out is the same new sign-in, a passkey or a recovery code on those steps, and **Sign out all devices**, which asks only for the password and ends the stolen session. "Use a key once" keeps working.
- **A code already used,** such as the one the owner just signed in with, gets its own error and isn't counted: "Wait for the next code". Today's code check doesn't tell the two apart, so step 1 adds that.
- **Why it is separate from the reveal unlock** (ADR-0033 §2), which starts the count of 10 reveals in 5 minutes over. This confirmation never does.
- **Where it is kept:** table `browser_session_ai_confirmations`, one row per session digest, with a foreign key to `auth_sessions` that deletes it with the session. It holds the time of the confirmation, the time of the password proof and the uses left. The wrong answers are on the owner's row in `account_second_factor`. So both work across API instances. Passkey challenges get two new purposes, which replaces the CHECK constraint from V29.
- **Every use checks all of it again:** the switches, a live browser session, active two-step sign-in, this session's confirmation and uses left, and the row. A missing confirmation answers `403 AI_KEY_CONFIRMATION_REQUIRED` with no provider call.

**Asking for the saved key.** The two AI routes take one optional field, `"savedKey": true`, in place of the header. A request with both, with neither, or with `false` and no header is refused. Keynest never falls back from one to the other, so the owner always knows which key was used. Bearer sessions, used by scripts, can't use a saved key.

**Routes.** `GET /api/v1/account/ai-keys` lists what §1 shows. All four account routes join the default-deny route inventory, the browser session's CSRF checks, the rate-limited `POST` routes and the body limits, and answer `no-store`.

### 6. Operator switch

`KEYNEST_AI_SAVED_KEYS_ENABLED`, default `false`, which also needs `KEYNEST_AI_ENABLED` and browser sessions. An upgrade therefore starts storing nothing new. With it off, saved keys aren't used and can only be listed and removed. The reseal, the cleanup and the deletions above keep running.

### 7. Backups, rollback and more than one instance

- **`.keynest` exports never contain saved keys,** and importing one neither brings any nor changes those in place.
- **Database backups** contain them sealed. They need the state directory (or the environment key) to open, as items do. A restore could bring back a key the owner has since removed, so the script that the restore guide already requires, `invalidate-restored-authority.sql`, also deletes every saved key. It is written for PostgreSQL; the guide gives the one statement to run on H2.
- **Going back to the previous release** can't stop the Vault from starting, in either direction, because saved keys are left out of those checks. That release ignores the new tables, so it may delete a retiring data key that a saved key still uses. After upgrading again, such a key is dropped and the owner saves it again. The rollback guide has operators delete all saved keys first.
- **More than one instance:** the key and the confirmation are in the database. The AI request limits are still counted per instance, as ADR-0010 says, so their totals multiply with instances.

### 8. Events and Recent activity

New events with the outcome only: `AI_KEY_SAVE`, `AI_KEY_REMOVE`, `AI_KEY_CONFIRM` and `AI_KEY_CONFIRM_PASSKEY`, which show in Recent activity, and `AI_KEY_USE`, which feeds the count on the Account page but stays out of the list, so that many uses can't push a reveal off it. The count is approximate, because events can be dropped under load and an operator can keep them for less than 7 days; the page then says since when. Keys that Keynest deletes by itself are counted in one log line without owners. No event or log line names the provider, the key or the text.

### 9. Manager Web

- **Account settings → AI settings** gets **Saved keys**. With two-step off it says "Turn on two-step sign-in to save a key" and links there.
- **The key field when saving** is the same input as in the AI forms. A browser must neither offer to save the key as a password nor write it to the files it keeps to restore tabs. A test in Chrome and Firefox looks for the key in the browser's profile on disk, after finding there a word typed next to it in an ordinary field. Edge shares Chrome's engine and isn't run.
- **Both AI forms** (the explanation, and step 1 of a website's own password rules) replace the key field with "Using your saved Google Gemini key" and a **Use another key once** button. The first press of **Suggest rules** or **Explain** in a session opens the confirmation, then carries on with that request.
- **Replacing the session without losing work.** Manager Web confirms under its browser-session lock and tells the other tabs, which refresh their CSRF value and keep their pages. This tab and the others keep the marker that pages use to notice a new sign-in, so forms keep what was typed. A `401` to a request sent before the replacement checks the session once more before the page is cleared. If the answer to the confirmation itself is lost, the browser holds an ended session and the owner signs in again.
- What the page says about the text sent to the provider, the free-tier note and one press per request don't change. "Keynest uses your key for this one request and doesn’t keep it" stays only where that is true.

## Alternatives refused

- **An OAuth sign-in** in front of the key. Two-step sign-in already proves the owner, and OAuth would add an outside sign-in service to trust.
- **A confirmation for every request.** It is as tiring as pasting the key, and tired owners approve without looking.
- **The password alone for the confirmation.** It proves nothing on another device.
- **A key kept in the page's memory.** Simpler, but it is lost at every reload and doesn't reach the owner's other devices. The owner chose the saved key.
- **A key that only the browser can open.** Keynest is server-managed ([ADR-0037](ADR-0037-zero-knowledge-study.md)), and the server makes the provider call, so it would see the key anyway.

## What risk is left

- **Whoever runs the server, or takes over its process,** can use or read saved keys, as they can the Vault (T06). A key used once is exposed only while it is used; a saved one for as long as it is saved. This is the main cost of the feature.
- **A script running in the owner's page, or a copy of the session taken after the confirmation,** can use the key without asking again: at most 5 requests a minute per instance and 50 per confirmation. One of the two requests carries up to 2,048 characters of free text to the provider under the owner's account. They can't read a saved key, but a script that is there while the owner types a key can.
- **Someone with the database but not the vault keys** doesn't get the key. They can see which providers an owner uses and when, delete a saved key, put back an older whole row, or mark a session as confirmed, as they can already remove a second factor (T25).
- **Backups** keep a removed key, sealed, until they are deleted.

**Threat model changes, if built:** a new row for stored provider keys, rated by the owner with build step 1. T02 and T25 gain the session confirmation. T06 and T07 name the new sealed value and its plain dates. T11's log canary gains the saved key. T16 points to the new row.

## Tests

- **Custody:** no plain key in any column; an envelope moved to another owner, provider, save or version refuses to open, including an old one after remove and save; no route returns the key; exports don't contain it; another owner's session never reaches it; concurrent owners' keys never mix; the demo key refused.
- **Deletion:** two-step off, off and on again, the three recovery scripts, 90 unused days, the compromise start, also when its keyring write fails and is retried, and an account row's deletion.
- **Keyring,** on PostgreSQL and H2: saving refused before data key writes, the reseal, a retiring data key kept while a saved key uses it, a damaged row deleted, an unavailable keyring deleting nothing, keyring off, and turning it on later.
- **Rollback:** to the previous release and back, with the legacy floor raised and with two-step turned off and on in between. The API starts every time.
- **Zero provider calls** when a switch is off, the session is a bearer, two-step is off, CSRF is missing, the confirmation is missing, used up, older than 12 hours in a 7-day session or from another session, both or neither key source is given, limits are spent, and on saving without a fresh password and code.
- **Confirmation:** right, wrong and replayed codes, a recovery code, Passkey required, a passkey made for another step, the fifth wrong answer across both uses and two instances, the count kept after a refusal, a password change and a replaced session, and cleared by a right answer; ten reveals before a confirmation still count after it; the old cookie refused afterwards; two uses at once with one left; and every way it ends.
- **Races:** remove, replace, sign-out, two-step off and a password change during the check and during an AI call; a late refusal not marking a replaced key; the reseal during a use.
- **The check:** mock servers for both providers, with the exact address, headers and empty body, no redirects or proxy, the key echoed back, and each row of §4's table.
- **Logs:** the T11 canary takes a saved key through saving, using, refusal and failure at TRACE.
- **Manager Web:** both forms with and without a saved key, the confirmation continuing the request, a second tab with a half-filled form, a request in flight during the replacement, the notices, keyboard and focus, and the key never in browser storage. The Chrome, Firefox and Safari fixtures save, confirm, use and remove a key. As built in step 2, they do it with both providers' names pointed at the test machine itself, where nothing answers, so no key can leave it: the key is saved unchecked, and a use fails only after the key was read. The API tests' mock providers cover the answers.

ADR-0019's evidence table gets a section for this use case from these tests.

## Build order

After the success test passes:

1. **API:** the migration, custody, reseal, routes, switch, events, scripts and tests. Security update (M-b, M-c, M-d).
2. **Manager Web:** Saved keys, the confirmation and both forms. New feature (M-a, M-b).
3. **Guides:** the account and operator pages, API reference, restore, rollback and migration notes, the amended ADRs, the threat model and the roadmap.

Turning the switch off undoes a step for owners; §7 covers going back a release.

## Questions for the owner, with the maintainer's suggestions

The owner accepted all five suggestions with D41.

1. **Accept a saved key per owner and provider, sealed like the authenticator secret, with the amendments in §2.** Suggestion: yes. The server already sees the key while using it; saving it makes that exposure last as long as the key is saved.
2. **One confirmation per session, with a code or a passkey, for up to 12 hours or 50 uses.** Suggestion: yes. Confirming also ends any copy of the session stolen earlier. Someone who copies it afterwards could use the key until then.
3. **Require two-step sign-in, and delete saved keys when it is turned off or after 90 days without use.** Suggestion: yes. "Use a key once" stays for everyone else.
4. **Off until the operator turns it on.** Suggestion: yes, as with the other AI features. The test site then needs one more setting.
5. **Build it in the three steps above, only after the success test passes.** Suggestion: yes.

## References

- [ADR-0026](ADR-0026-keyring-and-rotation.md), [ADR-0029](ADR-0029-manager-second-factor.md) §4, [ADR-0033](ADR-0033-open-security-risks.md) §2, [ADR-0034](ADR-0034-passkeys.md).
- Google: [models.get](https://ai.google.dev/api/models#v1beta.models.get). OpenAI: [retrieve a model](https://developers.openai.com/api/reference/resources/models/methods/retrieve/), [API key permissions](https://help.openai.com/en/articles/8867743-assign-api-key-permissions).
