# Re-test checklist for the private test deployment (December 2026)

This checklist re-tests four fixes on the [private test deployment](test-deployment.md), and confirms that the keyring stays off on Render:

| Case | What it re-tests | Issue | Fixed in |
| --- | --- | --- | --- |
| [1](#case-1-sign-in-while-render-is-asleep) | Sign-in while the Render API is asleep | #467 | #477, API answers checked in #485 |
| [2](#case-2-no-save-password-offer-for-backup-passphrases) | No save-password offer for export and restore passphrases | #466 | #474 |
| [3](#case-3-a-vault-action-after-the-session-was-revoked) | A Vault action after the session was revoked | #435 | #476 |
| [4](#case-4-a-stale-session-check-in-browser-session-mode) | A stale session check in browser-session mode | #435 | #476 |
| [5](#case-5-the-keyring-stays-off-on-render) | The keyring stays off on Render | D18 | #494 |

Every expected result below comes from the merged code and its tests; each case names the files. Case 4 uses a DevTools setting to create its condition. That setup is worked out from the code and has not been run yet, so a case 4 that doesn't produce the condition is recorded as **not reproduced**, not as a failure.

Use synthetic data only, as in the guide. Never write down or post a password, passphrase, setup token, cookie value, CSRF value, vault key or database credential.

## Before you start

**Deployment.**
- The test deployment from the [guide](test-deployment.md), with Vercel and Render on the same `REVISION`.
- `REVISION` must include #494, which turns the keyring on by default. Case 5 checks that Render keeps it off.
- **Before** you deploy that `REVISION` to Render, open the service's **Environment** and check that `KEYNEST_KEYRING_ENABLED` is there with the value `false`, and that `KEYNEST_VAULT_KEY_HEX` and `KEYNEST_VAULT_KEY_ID` are still set. Add `KEYNEST_KEYRING_ENABLED=false` first if it is missing ([why](keyring.md#hosts-without-a-persistent-disk)).
- After every Render deploy or restart, wait until it shows **Live**, then two more minutes, as the guide explains under [Render overlaps deploys](test-deployment.md#3-render-api-gives-api_origin).
- If Supabase paused the project, unpause it before you start.

**Account.** The first-owner account (step 5 of the guide). It is the only account that works on this setup, because Render's free tier blocks email. This page calls its email address `OWNER_EMAIL` and its password `OWNER_PASSWORD`.

**Vault data.** At least three synthetic items, labelled `Retest A`, `Retest B` and `Retest C`, each with a password made by the generator.

**Browsers.**
- Chrome and Microsoft Edge, current versions. Case 2 was first seen in Chrome 159 and Edge 158. Firefox is optional; its behaviour for case 2 is unverified.
- For cases 3 and 4 you need two windows that **don't** share cookies: two different browsers, or a normal window and a private window of the same browser.
- Keep DevTools at hand: **F12**, or **Ctrl+Shift+I** (**Cmd+Option+I** on macOS).

**Modes.** Run cases 1 to 3 twice: in browser-session mode (after step 7 of the guide), then in bearer mode (after step 9.3, before switching on again). Run case 4 in browser-session mode only, and case 5 once.

## How to record a result

Keep one line per case, mode and browser:

| Case | Mode | Browser and version | Result | What you saw |
| --- | --- | --- | --- | --- |
| 1 | bearer | Chrome 159 | Pass | outcome B, signed in after 48 s |

**Result** is one of:
- **Pass:** you saw an expected result.
- **Fail:** you saw something the case lists as a failure, or anything else not listed as expected.
- **Not reproduced:** the case's condition didn't happen, for example Render was still awake in case 1.
- **Blocked:** something outside the case stopped you, for example a paused database. Say what.

For a failure, also write down:
- the exact text on the screen;
- the time in UTC;
- from DevTools → **Network**, the name, **Status** and response **Content-Type** of the request that failed. Don't copy request or response bodies, headers with cookies, or CSRF values.

Each failure gets its own issue that links #278. Post the whole table in #278, or send it to me in the chat.

## Case 1: sign-in while Render is asleep

**What was wrong (#467).** After 30 idle minutes, signing in showed "Could not connect to Manager. Check API health and try again." while Render woke the API. A second attempt worked.

**Requirements.**
- Signed out in every tab of the browser you test with, and no Keynest tab open anywhere.
- Nobody uses `WEB_ORIGIN` or `API_ORIGIN` during the wait, including the health URL.
- No Render deploy or restart during the wait.

**Inputs.** `OWNER_EMAIL` and `OWNER_PASSWORD`.

**Steps.**
1. Sign out, and close every Keynest tab.
2. Wait at least 20 minutes. Render's free instance sleeps after 15 idle minutes.
3. Write down the time in UTC.
4. Open a new tab, open DevTools → **Network**, and tick **Preserve log**.
5. Open `WEB_ORIGIN/`, choose **Sign in**, enter `OWNER_EMAIL` and `OWNER_PASSWORD`, and choose **Sign in**. Start a stopwatch.
6. Watch the line under the form for up to 2 minutes. Don't choose Sign in again unless the form asks you to.
7. If the form asks you to sign in again, do it once with the same inputs.
8. In the Render dashboard, open **Logs**. Check that the API started after the time from step 3. Its start includes the line `Keyring is off (keynest.keyring.enabled=false): the vault key lives only in KEYNEST_VAULT_KEY_HEX.`

**Expected result.** You end on Overview, signed in, after one of these:
- **A.** Sign-in works with no extra message. Render held your request until the API was up.
- **B.** The form shows `Manager is starting up. Waiting for it to answer…`, then signs you in by itself. You don't type anything again.
- **C.** The form shows `Manager is starting up. Waiting for it to answer…`, then `Manager is ready now. Sign in again. The first attempt may have reached it, so it was not repeated automatically.` Signing in once more in step 7 works.
- **D.** After about 100 seconds the form shows `Manager is still starting. Wait a minute and try again. If this continues, check API health.` This passes only if the Render log shows that the API was still starting at that moment. Wait a minute, sign in again, and it must work.

Write down which outcome you saw and how long it took. The form waits at most 100 seconds, and it sends a sign-in again by itself at most once, and only when the first one most likely never reached the API. In browser-session mode, outcome B follows a starting page in answer to the first request (`/api/v1/browser/bootstrap`), and outcome C follows one in answer to `/api/v1/browser/login`.

**Not reproduced.** The Render log shows no new start after the time from step 3. Render was still awake: wait longer and run the case again.

**Fail.**
- `Could not connect to Manager. Check API health and try again.`, or in browser-session mode `Manager did not answer, so the sign-in result is unknown. …`, while the API is waking. Write down the failed request's status and Content-Type. A request that ended after about 20 seconds with no status is a timeout: #477 leaves timeouts and lost connections with their old message on purpose, so record it as a failure with the word "timeout", for a follow-up issue.
- A wrong-password message although the password is right.
- `Signing in…` or the starting message still showing after 2 minutes.
- The form asks you to sign in again more than once.

**Where the expected results come from.** `apps/manager-web/src/app/auth/api-wake.ts` (the three messages, the 100-second limit, which answers count as "starting"), `auth-form.component.ts` and `browser-session.service.ts`, with their tests `api-wake.spec.ts`, `auth-form.component.spec.ts` and `browser-cookie-mode.spec.ts`. `SignInBusyJsonHttpIntegrationTest` (#485) checks that the API's own 503 answers are JSON, so a busy API is never mistaken for one that is starting.

## Case 2: no save-password offer for backup passphrases

**What was wrong (#466).** In Chrome 159 and Edge 158, typing an export or restore passphrase made the browser offer to save or update the Keynest account password, paired with the signed-in email. Accepting would have replaced the saved account password with the passphrase. #474 stopped it in Chrome and Edge, but Firefox 162 still offered both until the fields stopped being password fields.

**Requirements.**
- Run it in Chrome, Edge and Firefox. One mode is enough: both builds use the same dialogs.
- The browser's own password manager is on (**Offer to save passwords** in its settings).
- No password-manager extension is active, or write down which one is.
- The three `Retest` items exist.
- If the browser offers to save a password at any point in this case, close the offer with its **X**. Don't choose **Never**: that would stop all offers for the site and hide the result.

**Inputs.**
- `OWNER_EMAIL` and `OWNER_PASSWORD`.
- The export passphrase: `retest export phrase 2026` (25 characters; at least 15 are needed).

**Steps.**
1. Sign in. If the browser offers to save the account password, choose **Save**. This saved entry is what the case protects.
2. Sign out and open **Sign in** again. Check that the browser offers or fills the saved password, then sign in with it.
3. Open **Vault**, choose **Export**, keep **All items in my Vault**, and choose **Review export**.
4. Fill in **Keynest account password** with `OWNER_PASSWORD`. The browser may offer to fill it from the saved entry; that is allowed.
5. Type the export passphrase into **Export passphrase** and **Confirm export passphrase**.
6. Choose **Verify and download encrypted file**. Wait for the `.keynest` file to download, then close the dialog.
7. Delete `Retest C`.
8. Choose **Restore**, pick the file from step 6, and type the export passphrase into **Backup passphrase**. Choose **Review encrypted file**.
9. The review lists `Retest C` as an item to add. Fill in **Current Keynest account password** with `OWNER_PASSWORD`, and choose **Verify and apply selected actions**.
10. Open **Restore** again and leave the dialog open. In DevTools, open **Issues**, then **Console**.
11. Close the dialog. Sign out, sign in with the password the browser fills in, and check that it works.

**Expected result.**
- Steps 5 to 9: no offer to save or update a password appears at any time, neither while you type nor after the download or the restore, and the address bar shows no save-password icon.
  Firefox may show a closed key icon in the address bar for the **account password**. Open it and choose the option to show the password: it must never hold the export passphrase.
- Step 9: `Retest C` is back in the Vault.
- Step 10: DevTools shows no "A form field element should have an id or name attribute" issue and no autocomplete issue for the fields on the page. #466 recorded 14 and 1 of them.
- Step 11: sign-in with the saved password works, so the saved entry is still the account password.

**Fail.**
- Any save or update offer while the Export or Restore dialog is open, or right after it, except Firefox's closed key icon holding the account password.
- Step 11 fails, or the browser's saved passwords for `WEB_ORIGIN` now hold the passphrase.
- Either form-field issue in step 10.

Safari on iOS may suggest a code from Messages in a passphrase field. That isn't a failure.

**Where the expected results come from.** `apps/manager-web/src/app/pages/vault/vault-export-dialog.component.html` and `vault-restore-dialog.component.html` (passphrase fields that use `ui/masked-input.directive.ts`, a text field drawn as dots with `autocomplete="one-time-code"` and the extension opt-outs; account-password fields marked `current-password`), `vault.component.html` and `ui/pagination.component.html` (an `id` or `name` on every field), and the specs next to them.

## Case 3: a Vault action after the session was revoked

**What was wrong (#435).** A Vault request refused because the session had ended showed a message, but the tab stayed signed in, unlike Overview.

**Requirements.**
- Two windows that don't share cookies, called **Window 1** and **Window 2** below.
- The `Retest A` item exists.

**Inputs.** `OWNER_EMAIL` and `OWNER_PASSWORD`.

**Steps.**
1. Window 1: sign in, open **Vault**, and expand `Retest A`. Leave it there.
2. Window 2: sign in, open **Account**, and choose **Sign out all devices**. Enter `OWNER_PASSWORD` as **Current account password**, and choose **Verify and sign out all devices**.
3. Window 1, without reloading: choose **Reveal** on `Retest A`.
4. Window 1: sign in again, open **Vault**, and choose **Reveal** on `Retest A`.

**Expected result.**
- Step 3: no password is shown. Window 1 signs out and goes to the home page, where **Sign in** is offered. You may see `Your session expired or is no longer valid. Sign in again.` for a moment first.
- Step 4: the password shows for 15 seconds.

**Fail.**
- Step 3 shows `This request was denied. Check the deployment permissions and API connection.`
- Step 3 leaves Window 1 on the Vault as if still signed in.
- Step 4 fails.

**Where the expected results come from.** `apps/manager-web/src/app/pages/session-failure.ts` (a 401 clears the tab's session), `pages/vault/vault.component.ts`, `layout/shell/shell.component.ts` (a signed-out tab returns to `/`) and `pages/http-error-message.ts` (the 401 text). Tests: `pages/session-failure.spec.ts`.

## Case 4: a stale session check in browser-session mode

**What was wrong (#435).** In browser-session mode, a Vault request refused because the tab's session check (its CSRF value) was out of date showed "This request was denied. Check the deployment permissions and API connection.", and nothing fixed the tab.

Normally a tab refreshes its session check when another tab changes the session, so the problem is hard to cause by hand. This case blocks that refresh in one tab with DevTools, then changes the password in another tab of the same browser.

**Requirements.**
- The browser-session build (after step 8 of the guide).
- Chrome or Edge, one window, two tabs called **Tab A** and **Tab B**. They share cookies.
- The `Retest A` item exists.

**Inputs.**
- `OWNER_PASSWORD`.
- A new synthetic password for the account, called `NEW_PASSWORD` below. Use it from step 4 on, and update the browser's saved password if it offers.

**Steps.**
1. Tab A: sign in, open **Vault**, and expand `Retest A`.
2. Tab A: open DevTools and its Command Menu (**Ctrl+Shift+P**, or **Cmd+Shift+P** on macOS). Type `block` and open the request-blocking panel (**Show Network request blocking**; newer versions may name it differently). Turn blocking on, add the pattern `*/api/v1/browser/bootstrap`, and leave it on.
3. Tab B: open `WEB_ORIGIN/account`. It is signed in.
4. Tab B: choose **Change password**. Enter `OWNER_PASSWORD` as **Current account password**, and `NEW_PASSWORD` as **New account password** and **Confirm new account password**. Choose **Verify and change password**. Tab B stays signed in.
5. Tab A: turn request blocking off again. Open the **Network** panel.
6. Tab A, without reloading: choose **Reveal** on `Retest A`.
7. Tab A: choose **Reveal** on `Retest A` again.

**Expected result.**
- Step 6: the reveal request shows status **403** in Network, and the page shows `This tab's session check was out of date. Try again. If this keeps happening, sign out and sign in again.` Tab A stays on the Vault, signed in. One `bootstrap` request follows the 403.
- Step 7: the password shows for 15 seconds.

**Not reproduced.** Step 6 shows the password straight away (status 200). The tab got a fresh session check some other way. Write down what Network showed.

**Fail.**
- Step 6 shows a 403 with `This request was denied. Check the deployment permissions and API connection.`
- Step 6 signs Tab A out.
- Step 7 fails again.

**Where the expected results come from.** `apps/manager-web/src/app/pages/session-failure.ts` (a 403 with a `browser_csrf_*` code refreshes the tab once and asks for a retry; nothing is repeated automatically), `auth/browser-session.service.ts` (`refreshPresentation`, and the refresh that other tabs' changes start), and on the API side `BrowserCsrfComponents.java` (`browser_csrf_required`) and `BrowserLifecycleFilter.java` (a password change issues a new session with a new CSRF value). Tests: `pages/session-failure.spec.ts`, `auth/browser-session.service.spec.ts`. The DevTools setup is worked out from this code and hasn't been run yet.

## Case 5: the keyring stays off on Render

**Why (D18).** #494 turns the keyring on by default. Render's free instance has no persistent disk, so a keyring file there would be lost at the next restart. Once a user saved an item, every later start would refuse. The owner decided on December 11, 2026 that the Render test deployment keeps the keyring off.

**Requirements.**
- `REVISION` includes #494, and both services run it.
- Access to the Render dashboard and to Supabase's **SQL Editor**.
- `KEYNEST_KEYRING_ENABLED=false` checked before the deploy, as under [Before you start](#before-you-start).

**Inputs.**
- `OWNER_EMAIL` and the current account password.
- A new item: label `Keyring check`, password from the generator.
- The SQL query `select count(*) from user_data_keys;`

**Steps.**
1. Render → **Environment**: check `KEYNEST_KEYRING_ENABLED` is `false`, and that `KEYNEST_VAULT_KEY_HEX` and `KEYNEST_VAULT_KEY_ID` are set. Don't reveal or copy the key.
2. Render → **Logs**: search for `Keyring` in the logs of the current instance's start.
3. Sign in, add the `Keyring check` item, and reveal it. Look at the password; don't write it down.
4. Supabase → **SQL Editor**: run the query.
5. Render → **Manual Deploy** → **Restart service**. Wait until **Live**, then two more minutes.
6. Render → **Logs**: search for `Keyring` again, in the new start.
7. Sign in (case 1 may apply), reveal `Keyring check` and `Retest A`.
8. Supabase: run the query again.

**Expected result.**
- Steps 2 and 6: each start logs `Keyring is off (keynest.keyring.enabled=false): the vault key lives only in KEYNEST_VAULT_KEY_HEX.` and never `Keyring created at` or `Keyring loaded from`.
- Steps 4 and 8: the count is `0`. Data key rows exist only with the keyring on.
- Step 7: both items reveal, and `Keyring check` shows the same password as in step 3.

**Fail.**
- A log line `Keyring created at …` or `Keyring loaded from …`: the keyring is on and will be lost at the next restart.
- The API doesn't start, and its log says `keyring refused: per-user data keys are in use`.
- A count above `0`.
- An item that doesn't reveal after the restart.

If it fails, stop testing. Set `KEYNEST_KEYRING_ENABLED=false` and follow [Hosts without a persistent disk](keyring.md#hosts-without-a-persistent-disk). Items saved while the keyring was on can't be opened again, so on this synthetic setup the simplest recovery is to restore the database from before the deploy, or start a new Supabase project.

**Where the expected results come from.** `apps/manager-api/src/main/java/dev/keynest/manager/keyring/KeyringConfiguration.java` (the keyring-off branch, its log line, and the refusal when data keys exist), `db/migration/V15__user_data_keys.sql` ("Rows exist only with the keyring on"), the environment table in [step 3 of the guide](test-deployment.md#3-render-api-gives-api_origin), and D18 in the [roadmap](../contributing/project/roadmap.md). Tests: `KeyringStartupIntegrationTest` (#494) checks that the keyring is on by default and that switching it off touches no state directory.
