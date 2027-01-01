# Saved AI provider keys

The Manager API and Manager Web implement [ADR-0041](../architecture/decisions/ADR-0041-saved-ai-keys.md). An owner with [two-step sign-in](../operators/second-factor.md) on can save one key per AI provider and use it for the [policy explanation](policy-explanations.md) and the [rules suggestion](policy-help.md#rules-suggestion) without pasting it again. It is off by default; see the [operator page](../operators/saved-ai-keys.md). The [account guide](../manager/account.md#saved-ai-keys) covers the pages.

No route returns a key or any part of one. Every answer is `no-store`. Refusals are `{"error":"<code>"}`.

## Routes

| Method | Path | Purpose |
| --- | --- | --- |
| GET | `/api/v1/account/ai-keys` | What the owner has saved, and whether this session may save or use a key |
| POST | `/api/v1/account/ai-keys/confirm` | Confirm this browser session with a code or a passkey |
| POST | `/api/v1/account/ai-keys` | Save or replace the key for one provider |
| POST | `/api/v1/account/ai-keys/{providerId}/remove` | Remove it |

Listing and removing work with a bearer session too, and whatever the switches are. Confirming, saving and using need a [browser session](../operators/browser-sessions.md), with its CSRF check.

### List

```json
{"available": true, "secondFactor": true,
 "providers": [{"id": "gemini", "name": "Google Gemini", "model": "gemini-3.5-flash-lite", "tried": true, "notice": {…}}],
 "keys": [{"providerId": "gemini", "providerName": "Google Gemini", "savedAt": "2026-12-31T10:00:00Z",
           "lastUsedAt": null, "refusedAt": null}],
 "uses": 0, "usesSince": "2026-12-24T10:00:00Z",
 "confirmation": {"until": "2026-12-31T22:00:00Z", "usesLeft": 50, "saveUntil": "2026-12-31T10:05:00Z"}}
```

- **`available`** is `true` when the switches are on and the request comes from a browser session. When it is `false`, `providers` is empty and `confirmation` is `null`.
- **`providers`** has the same entries as [`aiProviders`](policy-help.md#rules-suggestion).
- **`refusedAt`** says when the provider last refused the key. A later success clears it. Keynest never tries a refused key again by itself.
- **`uses`** counts uses of all the owner's saved keys since `usesSince`, normally the last seven days. It is approximate: security events can be dropped under load or kept for less time.
- **`confirmation`** is this session's, or `null`.

### Confirm

Takes exactly one of `{"code": "123456"}` or `{"passkey": "<credential JSON>"}`, and also `"password"` before saving a key. The passkey answers a check from `POST /api/v1/browser/passkey-check` with the purpose `ai-key-save` or `ai-key-use`. Recovery codes aren't taken, and neither are authenticator codes when **Passkey required** is on.

A right answer **replaces the browser session**: the response sets a new session cookie and carries the new `csrf` value, `expiresAt` and `confirmation`. The old cookie stops working at once. The session's start time and its counted reveals carry over.

A confirmation covers using saved keys until the session ends, for 12 hours or 50 uses, whichever comes first. A password change, turning two-step sign-in off, adding or removing a passkey, new recovery codes and switching **Passkey required** end the confirmations of all the owner's sessions. With the password it also covers saving for 5 minutes.

| HTTP | Code | Meaning |
| --- | --- | --- |
| 403 | `AI_KEY_PASSWORD_INCORRECT`, `AI_KEY_CODE_INCORRECT`, `AI_KEY_PASSKEY_INCORRECT` | Wrong answer; each counts toward five |
| 403 | `AI_KEY_CODE_ALREADY_USED` | A code works once, also after sign-in; wait for the next one. Not counted |
| 403 | `AI_KEY_PASSKEY_REQUIRED` | **Passkey required** is on |
| 403 | `AI_KEY_CONFIRMATION_CLOSED` | Five wrong answers, counted together with wrong codes on the other account steps. The route stays closed for this owner until they sign in again with an authenticator code or a passkey; a recovery code doesn't open it |
| 409 | `AI_KEY_SECOND_FACTOR_OFF`, `AI_SAVED_KEY_MISSING` | Two-step sign-in is off; or, without a password, no key is saved |
| 429 | `RATE_LIMITED`, `rate_limit_exceeded` | Too many wrong passwords in this browser session ([limits](../security/controls/login-throttling.md#passwords-given-again-in-a-browser-session)), or the per-client limit. Wait as long as `Retry-After` says |
| 503 | `AI_KEY_PASSWORD_BUSY`, `AI_KEY_FAILED` | Try again. After `AI_KEY_FAILED` the session may already have been replaced, so ask `/browser/bootstrap` first |

### Save

Takes `{"providerId": "gemini"}` with the key in `X-Keynest-AI-Key`. Keynest makes one read-only call to the provider, for the model's details, a list of models or the key's own details, which sends the key and nothing of the owner's, then seals the key. The answer is the key's list entry in `key`, and `checked`.

- **`checked: true`:** the provider accepted the key.
- **`checked: false`:** the provider gave no clear answer, for example a timeout, so the key is saved and its first use will tell. A restricted key can end up here with OpenAI, Anthropic and others, because it may not be allowed to read model details. A key for Z.ai, or for a server the operator added, always does, because Keynest knows no address to check one at and sends nothing. `checksKey` is `false` for those.
- **`400 AI_KEY_NOT_ACCEPTED`:** the provider refused the key, so it isn't saved. That is a 401, a 403 or an `API_KEY_INVALID` answer from Google, or a 400 from Grok, whose page gives it for a wrong key.

Checked against Google itself on December 31, 2026: it refuses a made-up key, and it accepted a working key when saving, which then served policy explanations. Anthropic refuses a made-up key too, checked the same day. How Google answers a restricted key, how Anthropic answers a working one, and all answers from OpenAI and the other providers are **not yet verified**.

Other refusals: `403 AI_KEY_PROOF_REQUIRED` (no password confirmation in the last 5 minutes), `409 AI_KEY_SECOND_FACTOR_OFF`, `409 AI_KEY_DEMO_KEY` and `409 AI_KEY_CUSTODY_NOT_READY` ([operator page](../operators/saved-ai-keys.md#before-you-turn-it-on)), `429 AI_RATE_LIMITED` or `AI_CAPACITY_LIMITED`, `401 AI_KEY_SESSION_ENDED` when the session or password changed meanwhile, `503 AI_KEY_FAILED`, and the AI routes' key and provider codes.

### Remove

Answers `{"removed": true}`, or `404 AI_SAVED_KEY_MISSING` when there was none. Older database backups still hold the sealed key, so revoke it at the provider to make it useless everywhere.

## Using a saved key

Both AI routes take the optional field `"savedKey": true` in place of the `X-Keynest-AI-Key` header:

```json
{"providerId": "gemini", "policyId": "keynest.default.v1", "savedKey": true}
```

A request with both, or with neither, is refused. Keynest never falls back from one to the other. No refusal below makes a provider call.

| HTTP | Code | Meaning |
| --- | --- | --- |
| 403 | `AI_KEY_CONFIRMATION_REQUIRED` | Confirm this session, then send the request again |
| 403 | `AI_KEY_SESSION_REQUIRED` | A bearer session can't use a saved key |
| 409 | `AI_SAVED_KEY_MISSING` | No key is saved for this provider |
| 503 | `AI_SAVED_KEY_UNAVAILABLE`, `AI_SAVED_KEYS_DISABLED` | The key couldn't be opened just now; or the switch is off |

## Events

`AI_KEY_SAVE`, `AI_KEY_REMOVE`, `AI_KEY_CONFIRM` and `AI_KEY_CONFIRM_PASSKEY` show in the owner's Recent activity. `AI_KEY_USE` only feeds the count. They hold the outcome, never the provider or the key ([security events](../security/events.md)).
