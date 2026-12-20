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

**Recent activity** in Account settings lists what happened on your account in the last seven days, newest first: the time, what was done (for example *Revealed a password* or *Changed the password*) and whether it was refused or failed. Above the list it says how many passwords were revealed on the account in those seven days. It shows at most 50 entries and nothing else: no address, item or password. Sign-ins don't appear yet, because Keynest records them before it knows the account. The newest action can take a moment to appear. If you see something you did not do, change your password and use **Sign out all devices**.

## Two-step sign-in

Two-step sign-in is optional. With it on, your password alone no longer signs in: Keynest also asks for a 6-digit code from an authenticator app on your phone (any app that supports time-based codes, for example Google Authenticator, Microsoft Authenticator, 1Password or Aegis). Someone who learns your password still can't sign in without your phone. It doesn't protect a device that is already signed in, and it can't stop a fake site that tricks you into typing a code.

**Turn it on** in Account settings, under **Two-step sign-in**:

1. Choose **Turn on two-step sign-in** and enter your account password.
2. In your authenticator app, add an account by scanning the QR code, or type the key shown under it. Keep the key private: anyone with it can make your codes.
3. Enter the code the app shows and choose **Confirm code**.
4. Save the ten recovery codes: **Copy** or **Download** them and keep them somewhere safe, away from your phone, such as a password manager or a printed copy. Each code signs you in once if you lose your phone. They are shown only now. Tick **I saved my recovery codes somewhere safe**, then **Done**.

Turning it on signs out your other devices and browsers; this one stays signed in. If the section says that turning it on is switched off on this Keynest server, ask its operator.

**Signing in** then has two steps. After your password, enter the code your authenticator app shows for Keynest. Or choose **Use a recovery code** and enter one of your saved codes; each works once. After five wrong codes, after five minutes, or if you reload the page, Keynest asks for your password again (on servers that use browser sessions, signing in from another tab meanwhile does the same). Wrong codes count toward the sign-in limit like wrong passwords. If correct codes keep being refused, check that your phone's time is set automatically.

**After setup**, the section shows how many recovery codes you have left and warns when three or fewer are left.

- **New recovery codes** asks for your password and a code from the app, then shows ten new codes. The old ones stop working.
- **Turn off** asks for your password and a code from the app or a recovery code. Your password alone then signs you in, and your current sessions stay signed in.
- **New phone:** while you can still sign in, turn two-step sign-in off and on again with the new phone. If the old phone is gone, sign in with a recovery code first.
- **Lost both the phone and every recovery code:** you can't turn it off yourself. The operator of your Keynest server can remove it after confirming who you are ([operator steps](../operators/second-factor.md)). Your account, password and Vault are kept, and you then sign in with your password and set it up again.

Scripts that sign in to the Manager API with your password stop working while two-step sign-in is on.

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
