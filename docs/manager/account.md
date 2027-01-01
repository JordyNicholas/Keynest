# Account and workspace

## Entry and navigation

On the homepage, choose **Start your vault** or **Sign in**. On the unreleased candidate, **Start your vault** asks only for your email. If this instance has mail configured, open the link, choose/confirm your password and submit explicitly; then sign in normally. Links expire after ten minutes and can be replaced. Missing mail keeps signup unavailable. A new, empty installation instead creates its first owner on the `/setup` page with the one-time token from the API log; see [first-owner bootstrap](../security/controls/first-owner-bootstrap.md). Existing owners retain sign-in/Vault access and can request verification from Account using their current password; open and confirm the link in the same initiating tab/session. Never forward a link or paste it into support. An uncertain activation may have completed: try ordinary sign-in with your chosen password before requesting another link. Requests are limited and never automatically retried. See the [transition guide](../operators/account-activation.md). Published v0.1.1 still uses direct registration with a minimum of 15 Unicode code points. Your Keynest password authenticates you to the instance. The server vault key is configured separately. The shared sign-in and signup dialog clears inputs on cancellation and returns keyboard focus to its trigger.

Successful sign-in opens **Overview** by default. Explicit safe in-app return links can send you to a Vault item or the Account AI setup. A signed-out workspace URL redirects to the homepage. **Account settings** contains profile, security, password rules, optional AI, diagnostics, and help.

| Destination | Purpose |
| --- | --- |
| `/`, `/#generator`, `/#check` | Public homepage and local password tools |
| `/?auth=signin`, `/?auth=signup` | Sign-in and signup dialogs |
| `/setup` | First-owner setup of an empty installation (setup token from the API log) |
| `/overview` | Signed-in Vault summary |
| `/vault` | Find and manage saved items |
| `/vault/new`, `/vault/edit/:itemId`, `/vault/rotate/:itemId` | Add, edit, or rotate a saved login |
| `/tools` | Password tools using the selected account policy |
| `/account` | Account settings |

Desktop navigation uses the sidebar. On phones, scroll the top navigation horizontally to reach other sections. Use the [Vault guide](vault.md) or [password tools guide](password-tools.md) for the individual workflows.

## Change your password or sign out

- **Sign out** in the sidebar or Account settings ends the browser's current session. On a network error, Keynest clears the session in the current tab. Server revocation requires the API to receive it.
- **Sign out all devices** in Account settings verifies your current password and revokes all account sessions, including this tab.
- **Change password** in Account settings verifies the current password, saves the replacement, and issues a fresh session for the current browser. If the outcome is uncertain, sign in again with the new password first. See [runtime guidance](../operators/runtime.md#changing-the-account-password).

Owner-wide sign-out and password change are available on unreleased `main`. Vault item passwords are managed independently in [Vault](vault.md).

## Recent activity

**Recent activity** in Account settings lists what happened on your account in the last seven days, newest first: the time, what was done (for example *Revealed a password* or *Changed the password*) and whether it was refused or failed. Above the list it says how many passwords were revealed on the account in those seven days. It shows at most 50 entries, the newest ones, and nothing else: no address, item or password. Sign-ins take their place in those 50 too. Finished sign-ins are listed too, with how they were finished: the password alone, a code, a recovery code or a passkey. A refused sign-in isn't, because Keynest doesn't tie one to an account. The newest action can take a moment to appear. If you see something you did not do, change your password and use **Sign out all devices**.

## Two-step sign-in

Two-step sign-in is optional. With it on, your password alone no longer signs in: Keynest also asks for a 6-digit code from an authenticator app on your phone (any app that supports time-based codes, for example Google Authenticator, Microsoft Authenticator, 1Password or Aegis). Someone who learns your password still can't sign in without your phone. It doesn't protect a device that is already signed in, and a code alone can't stop a fake site that tricks you into typing it: for that, add a [passkey](#passkeys) and turn on **Passkey required**.

**Turn it on** in Account settings, under **Two-step sign-in**:

1. Choose **Turn on two-step sign-in** and enter your account password.
2. In your authenticator app, add an account by scanning the QR code, or type the key shown under it. Keep the key private: anyone with it can make your codes.
3. Enter the code the app shows and choose **Confirm code**.
4. Save the ten recovery codes: **Copy** or **Download** them and keep them somewhere safe, away from your phone, such as a password manager or a printed copy. Each code signs you in once if you lose your phone. They are shown only now. Tick **I saved my recovery codes somewhere safe**, then **Done**.

Turning it on signs out your other devices and browsers; this one stays signed in. If the section says that turning it on is switched off on this Keynest server, ask its operator.

**Signing in** then has two steps. After your password, enter the code your authenticator app shows for Keynest. Or choose **Use a recovery code** and enter one of your saved codes; each works once. After five wrong codes, after five minutes, or if you reload the page, Keynest asks for your password again (on servers that use browser sessions, signing in from another tab meanwhile does the same). Wrong codes count toward the sign-in limit like wrong passwords. If correct codes keep being refused, check that your phone's time is set automatically.

**After setup**, the section shows how many recovery codes you have left and warns when three or fewer are left.

- **New recovery codes** asks for your password and a code from the app, then shows ten new codes. The old ones stop working.
- **Turn off** asks for your password and a code from the app or a recovery code (with **Passkey required** on, a passkey or a recovery code). Your password alone then signs you in, your passkeys are removed from Keynest, and your current sessions stay signed in.
- **New phone:** while you can still sign in, turn two-step sign-in off and on again with the new phone. If the old phone is gone, sign in with a recovery code first.
- **Lost both the phone and every recovery code:** you can't turn it off yourself. The operator of your Keynest server can remove it after confirming who you are ([operator steps](../operators/second-factor.md)). Your account, password and Vault are kept, and you then sign in with your password and set it up again.

**Wrong passwords after signing in** are limited too. After five in a minute, every step in that browser session that asks for your password again waits half a minute.

**Wrong codes after signing in** have a limit of their own. After five wrong codes in a row to confirm reveals, add a passkey, make new recovery codes or turn two-step sign-in off, Keynest takes no code from your app for those steps until you sign out and sign in again with a new code or a passkey. Using a passkey for one of them also ends the wait, and recovery codes keep working where they are accepted. A code you already used isn't counted. The count is shared with the confirmation for [saved AI keys](#saved-ai-keys).

Scripts that sign in to the Manager API with your password stop working while two-step sign-in is on.

### Passkeys

A passkey lets your phone, computer or security key confirm it's you, instead of typing a code. It only works on your Keynest server's own address, so a fake site can't use it. Your password is still asked for first. Passkeys need two-step sign-in on, and your Keynest server must use browser sessions; if the **Passkeys** section isn't under **Two-step sign-in**, ask the operator ([operator page](../operators/passkeys.md)).

**Add a passkey** under **Two-step sign-in → Passkeys**: choose **Add a passkey**, give it a name you'll recognise (such as *Work laptop*), enter your password and a code from your authenticator app (with **Passkey required** on, use one of your passkeys instead), then follow your browser's prompt. Where it asks, you can keep the passkey on this device, on your phone or in your password manager. You can add up to ten; adding a second one, on another device, means losing one device doesn't leave you with only codes. The list shows when each was added and last used, and whether it syncs to your other devices. **Rename** changes its name; **Remove** asks for your password. Removing it from Keynest doesn't delete it from your device or password manager, so remove it there too if you no longer use it.

**Signing in** after your password, choose **Use your passkey** and follow your browser's prompt. You can still enter a code or use a recovery code instead, unless **Passkey required** is on. When the vault asks you to confirm it's you before revealing more passwords, **Continue with a passkey** works there too.

**Passkey required** stops codes from your authenticator app from signing in, or confirming anything, anywhere. That is what stops a fake site that collects your password and a code. Turning it on asks for your password and a passkey, and signs out your other devices and browsers. While it's on:

- signing in, confirming reveals, making new recovery codes and turning two-step sign-in off take a passkey instead of a code;
- your recovery codes still work, in case you lose every passkey. Keynest never asks for one in an email or message, so only use one if you lost your passkeys or your phone;
- your last passkey can't be removed; turn **Passkey required** off first;
- scripts that sign in with your password and a code stop working.

To turn it off, choose **Turn off** under **Passkey required**, enter your password and use a passkey, or choose **Use a recovery code** if you've lost them. Codes from the app then work again.

If your Keynest server moves to a new address, your passkeys usually stop working there (your operator can set it up so a move within one domain keeps them). Sign in with a code, or a recovery code if **Passkey required** is on, then remove the old passkeys and add new ones. If you've lost every passkey and every recovery code while **Passkey required** is on, the operator can remove two-step sign-in for you after confirming who you are, as for a lost phone.

Passkeys are checked in Chrome and Firefox; Edge uses the same engine as Chrome. Safari hasn't been checked yet. If your browser can't use passkeys, the section says so, and codes still work unless **Passkey required** is on.

## Saved AI keys

If your server's operator has turned it on, you can save your own key for each AI provider it offers, such as OpenAI or Google Gemini, instead of pasting it each time. You need [two-step sign-in](#two-step-sign-in) on. A server that your operator added may need no key at all.

**Save a key** in **Account settings → AI settings → Saved keys**: choose **Save a key**, pick the provider if there is more than one, paste the key and choose **Save the key**. Keynest asks for your password and a code from your authenticator app, or your password and a passkey. It then checks the key with the provider, where the provider has a way to, and saves it encrypted. It never shows the key again. If the check gets no clear answer, Keynest saves the key anyway and says so.

**Use it.** The policy explanation and **Suggest rules** then say which saved key they use. The first time after you sign in, Keynest asks for a code or a passkey, then goes on with your request. It asks again after 12 hours or 50 requests. Choose **Use another key once** to paste a different key for one request.

**Replace or remove it** in the same place. After removing a key, also revoke it at the provider, because older backups of the server can still hold it, encrypted. If the provider refuses your key, the page says when.

Keynest deletes a saved key you haven't used for 90 days, and all of them when you turn two-step sign-in off. Whoever runs your Keynest server could read a saved key, as they could your Vault. If you don't want that, keep pasting a key for each request.

After five wrong answers, here or to the other steps that ask for [a code](#two-step-sign-in), Keynest stops asking for this confirmation until you sign out and sign in again with a code from your authenticator app or a passkey. A recovery code isn't enough.

## Connected agents

If your server's operator has turned it on, you can let an AI agent, such as Claude Code, ask your Keynest about password rules. It can read Keynest's built-in rules, look up the rules websites publish, and see what your Keynest offers agents. **It can't see your Vault:** no passwords, names, addresses, usernames or counts. What it reads goes to the company that runs its AI model.

**Connect Claude Code:**

1. Under **Account settings → Connected agents**, open **AI agents that can ask this Keynest for public password rules** and copy the address shown there.
2. In a terminal, run `claude mcp add --transport http --scope user keynest <the address>`. Without `--scope user`, Claude Code finds it only in the folder you are in.
3. In Claude Code, run `/mcp`, choose **keynest** and sign in. Your browser opens Keynest's page.
4. **Before you type anything, check that the address in your browser is your own Keynest.** Then sign in if it asks. Check who is asking and where you will be sent back to, which is `localhost` or `127.0.0.1` for an agent on your own computer.
5. Choose 1, 7 or 30 days, give your password, plus a code or a passkey with [two-step sign-in](#two-step-sign-in) on, and choose **Connect**.

**Continue only if you just started this yourself.** Any program on your computer can say that it is Claude Code, and Keynest can't prove that it is. If you're unsure, choose **Cancel**.

**Beware of a copy of this page.** A false agent could open a page that looks like Keynest's. The password and code you type there would open your whole account, your Vault included. Turning on [**Passkey required**](#passkeys) stops that, as long as you never type a recovery code there.

**Connect another agent.** Under **Agents you added**, choose **Add an agent** and give it a name and the return address the agent shows you, often called a redirect or callback URL. Keynest gives you a client ID to paste into the agent. You can add 10. **Remove** takes one off the list and ends its connections.

**Disconnect** an agent in the same place. It stops working at once and needs no password. A connection also ends at its date, and when you change your password or sign out everywhere. **Past connections** says why each one ended. You can have 10 at a time.

After five wrong passwords, codes or passkeys in a row, Keynest stops approving agents until you sign out and sign in again. Only approving stops; agents that are already connected carry on.

No real agent has been tried with Keynest yet, so these steps follow Claude Code's own documentation as of January 1, 2027.

## What the overview means

| Element | What it shows |
| --- | --- |
| Password health | Checks your saved passwords on request: rules, shared passwords and expiry. See [Password health](vault.md#password-health) |
| Vault items | Total saved items. Opens Vault |
| Need attention | Items already expired or with strictly less than 14 days remaining |
| Next expiry | Earliest future expiry. Opens that item when present |
| Expiry distribution | Five expiry groups with links to their Vault filters |
| Needs your attention list | Up to five items, earliest expiry first |
| Password rules | Effective account policy and links to change or check it |
| Recent item changes | Up to five current items ordered by last update |

**Refresh** loads a new snapshot. The timestamp describes when the counts and summaries were calculated. Recent changes show current items and their latest update timestamps. See [the overview API](../api/vault-browsing.md#overview) for exact count and expiry rules. For platform test evidence, see the [MVP rehearsal](../archive/mvp-release-evidence.md) and [supplementary checks](https://github.com/JordyNicholas/Keynest/issues/268).

## States and verification

An empty Vault offers a first-item action. An unavailable overview offers a retry or sign-in path. See the [browser rehearsal](../archive/mvp-release-evidence.md#full-stack-browser-rehearsal) and [supplementary platform checklist](https://github.com/JordyNicholas/Keynest/issues/268) for verification scope.
