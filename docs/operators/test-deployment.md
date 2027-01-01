# Private test deployment: Vercel, Render and Supabase

This guide sets up a **private test deployment** of Keynest and uses it to gather the real-HTTPS evidence for #278 and the human browser walkthrough.

- Manager Web runs on Vercel.
- Manager API runs on a free Render web service.
- PostgreSQL runs on Supabase.
- Vercel forwards `/api/v1` to Render, so the browser sees **one origin**. Browser sessions (#413) need that.

This is not a public release. Use synthetic test data only: no real passwords, no real accounts. Don't share the URL. Keep the walkthrough account to yourself.

**The maintainer's own test site** has been at the public homepage, `https://keynest-manager.vercel.app`, since December 26, 2026: the repository's Vercel project follows `main` and has the routing rule from [step 11](#11-follow-main-automatically). Its address is public, so read [A public address](#a-public-address) before you do the same.

The commands below are for **Windows PowerShell**, run from your Keynest checkout. A note under each block gives the macOS or Linux form where it differs. You need:
- Git, Node.js 22 (the version CI uses) and Python 3.10 or later;
- the [Vercel CLI](https://vercel.com/docs/cli): `npm i -g vercel`, then `vercel login`;
- accounts on Supabase, Render and Vercel.

You enter every secret yourself, in the provider dashboards. Never paste one into an issue, a commit or a chat.

## The three values this guide uses

| Name | Example | You get it in |
| --- | --- | --- |
| `REVISION` | a 40-character commit SHA | step 0 |
| `WEB_ORIGIN` | `https://keynest-test.vercel.app` | step 2 |
| `API_ORIGIN` | `https://keynest-api-test.onrender.com` | step 3 |

Write them down as you get them; later steps paste them into commands and settings. Each one starts with `https://` and has no trailing slash.

Steps 0 to 10 set the deployment up at one fixed revision. Afterwards, [step 11](#11-follow-main-automatically) can make both services follow `main` by themselves.

The order matters. Render needs `WEB_ORIGIN`, and the Vercel proxy needs `API_ORIGIN`. So Vercel gets a first deploy without the proxy (step 2), then Render (step 3), then Vercel again with the proxy (step 4).

## 0. Pick the revision

```powershell
git fetch origin
git checkout origin/main
git rev-parse HEAD
```

The printed SHA is `REVISION`. Render, Vercel and the local checker build all use this exact commit. If you move to a newer commit later, first check that Render has `KEYNEST_KEYRING_ENABLED=false` (step 3), then redeploy both services and rerun the checks.

## 1. Supabase (database)

1. Create a **new, empty** project, and note its region. Flyway baselines a non-empty `public` schema, which would skip the first migration.
2. Under the project's API settings, turn the **Data API off**. Keynest talks to PostgreSQL over JDBC only. With the Data API on, Supabase's default grants on `public` tables could expose Keynest's tables, including ciphertexts, password hashes and session digests, over HTTP. After saving, reopen the setting and check that it still reads as disabled.
3. Open **Connect** and choose the **Session pooler** (port 5432, IPv4). Note:
   - the host;
   - the user, which looks like `postgres.<project-ref>`;
   - the database password.

## 2. Vercel project, first deploy (gives `WEB_ORIGIN`)

Steps 2 and 4 set up a **separate** Vercel project from the command line, which stays at one `REVISION`. If you already have a Vercel project that deploys `main` from Git, you can use that one instead: its production domain is `WEB_ORIGIN`, so skip this step and step 4, do step 3, then [step 11](#11-follow-main-automatically).

1. **Export `REVISION`** into a folder next to your checkout. Write the archive to a file: in PowerShell, piping `git archive` into `tar` damages the archive.

   ```powershell
   Remove-Item -Recurse -Force ..\keynest-vercel-stage -ErrorAction SilentlyContinue
   mkdir ..\keynest-vercel-stage
   git archive --format=tar -o ..\keynest-vercel-stage.tar REVISION
   tar -xf ..\keynest-vercel-stage.tar -C ..\keynest-vercel-stage
   Remove-Item ..\keynest-vercel-stage.tar
   python scripts/vercel_proxy_config.py --stage ..\keynest-vercel-stage
   ```

   On macOS or Linux, the same commands work with `rm -rf`, `mkdir -p`, `/` separators and `python3`.

   The folder must contain `vercel.json`, `apps` and `scripts`, and no `.git`. The last command must print a line ending in `.vercelignore (no negations)`. Without an API origin it changes only the folder's `.vercelignore`: the Vercel command-line upload from Windows didn't honour that file's exceptions, so it left out a file the build needs (#469).
2. **Create the project**, from inside that folder:

   ```powershell
   cd ..\keynest-vercel-stage
   vercel link
   ```

   Answer the prompts like this:
   - set up the folder: **yes**;
   - link to an existing project: **no**;
   - project name: `keynest-test`, or any name you like;
   - code directory: `./`;
   - change the detected settings: **no**, because `vercel.json` provides them.

   Don't connect the project to Git yet. A deploy from Git uses the repository's `vercel.json`, which has no proxy, so the site would lose the API until the routing rule in [step 11](#11-follow-main-automatically) exists.
3. In the Vercel dashboard, open the new project, then **Settings → Environment Variables**. There must be **no** `KEYNEST_API_BASE_URL`, `KEYNEST_SESSION_TRANSPORT` or `KEYNEST_BEARER_BUILD`: the build then uses the same-origin `/api/v1` and the cookie session (browser sessions, ADR-0033). The bearer is only for the rollback in step 9. Under **Settings → General → Node.js Version**, choose 22.x or later: Manager Web needs Node 22.22.3 or later.
4. **Deploy**, still inside the folder:

   ```powershell
   vercel deploy --prod
   ```

   This first deploy has no API behind it yet. The home page loads, and nothing else works until step 4. That is expected.
5. Open the project's **Settings → Domains**. The production domain shown there, for example `https://keynest-test.vercel.app`, is `WEB_ORIGIN`. Don't use the long per-deployment URL that the CLI prints: the Origin and CORS checks accept only the production domain.
6. Return to your checkout: `cd ..\Keynest`, or wherever your checkout is.

## 3. Render (API, gives `API_ORIGIN`)

1. **New → Web Service**, connect the `JordyNicholas/Keynest` repository, and set:
   - **Language:** Docker;
   - **Branch:** `main`;
   - **Region:** the one closest to your Supabase region;
   - **Instance type:** Free;
   - under **Advanced**:
     - **Dockerfile Path:** `deploy/Dockerfile.api`;
     - **Docker Build Context Directory:** `.`;
     - **Health Check Path:** `/actuator/health/readiness`;
     - **Auto-Deploy:** **Off** while you set up and test one fixed `REVISION`. Otherwise every merge to `main` restarts the API mid-test with code the Web doesn't match. [Step 11](#11-follow-main-automatically) turns it on.
2. In the same form, under **Environment Variables**, add these:

   | Variable | Value |
   | --- | --- |
   | `SPRING_PROFILES_ACTIVE` | `docker,prod` |
   | `KEYNEST_JDBC_URL` | `jdbc:postgresql://<pooler-host>:5432/postgres?sslmode=require` |
   | `KEYNEST_DB_USER` | `postgres.<project-ref>` |
   | `KEYNEST_DB_PASSWORD` | the Supabase database password |
   | `KEYNEST_VAULT_KEY_HEX` | a new random key; see below |
   | `KEYNEST_VAULT_KEY_ID` | `vault-v1` |
   | `KEYNEST_KEYRING_ENABLED` | `false` |
   | `KEYNEST_CORS_ALLOWED_ORIGINS` | `WEB_ORIGIN` from step 2 |
   | `KEYNEST_BROWSER_ORIGIN` | `WEB_ORIGIN` from step 2 |
   | `KEYNEST_PASSWORD_HASHING_MAX_CONCURRENT` | `1` (each password hash uses 64 MiB) |
   | `JAVA_TOOL_OPTIONS` | `-XX:-HeapDumpOnOutOfMemoryError -XX:-CreateCoredumpOnCrash -XX:+DisableAttachMechanism -XX:ErrorFile=/dev/null -XX:MaxRAMPercentage=40` |

   To make the vault key, run `python -c "import secrets; print(secrets.token_hex(32))"` (`python3` on macOS or Linux). Paste the 64 hex characters straight into Render, and keep one copy offline. Without it, the stored items can't be read.

   About the other values:
   - **`KEYNEST_KEYRING_ENABLED=false`** keeps the vault key in the environment. Render's free instance has no persistent disk, so a keyring file would be lost at the next deploy ([keyring](keyring.md)). The keyring is on by default since the last step of ADR-0026's first slice, so this setting is required: without it, the API would create a keyring file that the next restart loses, and once anyone saves an item every later start refuses. A service created before this line existed must get the variable before it deploys a newer commit ([Hosts without a persistent disk](keyring.md#hosts-without-a-persistent-disk)).
   - **`JAVA_TOOL_OPTIONS`** replaces the Dockerfile value, so the flags it already sets are repeated.
   - **`sslmode=require`** encrypts the database connection but doesn't verify Supabase's certificate. That is acceptable for synthetic data only; see the known limits.
   - **`KEYNEST_BROWSER_ORIGIN`** turns browser sessions on, because `KEYNEST_BROWSER_SESSION_ENABLED` defaults to `auto`. Don't add `KEYNEST_BROWSER_SESSION_ENABLED` = `false`: the cookie build can't sign in against an API with browser sessions off.
   - **`KEYNEST_CORS_ALLOWED_ORIGINS`** is needed even though the browser sees one origin. Vercel forwards the browser's `Origin` to Render, where it looks like a cross-origin call.
3. Create the service. Render starts a deploy of the latest `main` commit. In the service's **Events**, check that the deployed commit is `REVISION`. If it isn't, use **Manual Deploy → Deploy a specific commit** and choose `REVISION`.
4. The service URL at the top of the page, for example `https://keynest-api-test.onrender.com`, is `API_ORIGIN`. Wait until `API_ORIGIN/actuator/health/readiness` shows `{"status":"UP"}` in a browser. The first start on the free instance can take several minutes.

**Render overlaps deploys.** Every deploy, including one that only changes an environment variable, starts the new instance and keeps the old one serving until the new one is healthy. It then stops the old one about 60 seconds later. The browser-session procedure assumes one instance at a time. So after every Render deploy in this guide:
- wait until the deploy shows **Live**, then **two more minutes**;
- don't sign in or use the app during that time.

When you change an environment variable later, choose **Save and deploy**. Don't choose "Save, rebuild, and deploy": that builds whatever `main` is now, which may no longer be `REVISION`.

## 4. Vercel with the API proxy

This is the deploy you test. Later steps call it **redeploy the Web**.

1. **Export `REVISION` again, and add the proxy.** From your checkout:

   ```powershell
   Remove-Item -Recurse -Force ..\keynest-vercel-stage -ErrorAction SilentlyContinue
   mkdir ..\keynest-vercel-stage
   git archive --format=tar -o ..\keynest-vercel-stage.tar REVISION
   tar -xf ..\keynest-vercel-stage.tar -C ..\keynest-vercel-stage
   Remove-Item ..\keynest-vercel-stage.tar
   python scripts/vercel_proxy_config.py --stage ..\keynest-vercel-stage --api-origin API_ORIGIN
   ```

   On macOS or Linux, use `python3`.

   The last command must print `rewrote …vercel.json (proxying /api/v1 to the given origin)` and a line ending in `.vercelignore (no negations)`. It changes only those two files in the exported folder. In `vercel.json`:
   - it adds a rewrite of `/api/v1/*` and of `/.well-known/oauth-authorization-server` to Render, ahead of the single-page fallback. AI agents look for the second one at the root of the site; it answers `404` while [agent tools](../architecture/decisions/ADR-0044-read-only-agent-tools.md) are off;
   - it applies the Web security headers to every other path, so API responses keep the API's own, stricter headers;
   - it adds headers that stop Vercel's CDN from caching any API response, and tell browsers not to store API responses where the API doesn't say so itself.

   Your Render hostname exists only in that folder and in the Vercel project, never in the repository.
2. **Link and deploy**:

   ```powershell
   cd ..\keynest-vercel-stage
   vercel link
   vercel deploy --prod
   ```

   For `vercel link`, answer **yes**, then link to an **existing** project, and choose the one from step 2. The deploy replaces step 2's deploy at the same `WEB_ORIGIN`.

   Return to your checkout afterwards.
3. **Check the proxy.** It must be the API that answers, with no CDN caching. Use `curl.exe`: in Windows PowerShell, plain `curl` runs a different command. On macOS or Linux, use `curl`. Run this three times:

   ```powershell
   curl.exe -sI WEB_ORIGIN/api/v1/tools/health
   ```

   Every response must show:
   - `content-type: application/json`;
   - exactly one `content-security-policy`, equal to `default-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'none'`;
   - a `cache-control` containing `no-store`;
   - no `x-vercel-cache: HIT`.

   Then run `curl.exe -sI WEB_ORIGIN/api/v1/vault/items`. It must answer `401`, with the same API policy and exactly one `cache-control`, containing `no-store`.

   Finally, `curl.exe -sI WEB_ORIGIN/` must show the Web's policy instead (`frame-ancestors 'none'; object-src 'none'; …`).

   If an API response is HTML, shows the Web's policy, or shows two policies, the proxy configuration wasn't applied as the tool intends. Stop and report what you saw.

## 5. First owner

1. Within 60 minutes of the API's latest start, open the Render logs and find the line with `KEYNEST SETUP TOKEN`. If more than an hour has passed, restart the service and look again.
2. Open `WEB_ORIGIN/setup`, paste the token and create the owner with a test email address and a new test password.

## 6. Ingress evidence, browser-session mode

Build the same Web locally so the checker can compare it with what Vercel serves:

```powershell
git checkout REVISION
npm ci --prefix apps/manager-web
Remove-Item Env:KEYNEST_SESSION_TRANSPORT, Env:KEYNEST_BEARER_BUILD -ErrorAction SilentlyContinue
npm run build --prefix apps/manager-web
python scripts/check_https_ingress.py --probe --web-url WEB_ORIGIN/ --api-url WEB_ORIGIN/api/v1 --web-build apps/manager-web/dist/manager-web/browser --revision REVISION
```

On macOS or Linux, use `unset KEYNEST_SESSION_TRANSPORT KEYNEST_BEARER_BUILD` before the build, and `python3`. Save the checker's report.

Run the checker from the same revision Render runs. A checker newer than the API fails `API_DEMO_SETTINGS` with `HEALTH_BODY`, because an older API's health answer lacks the demo fields; redeploy Render from that revision first. This setup passes that check: the Docker and `prod` profiles refuse the demo key and keep the demo seal and open off. The report's `keyExchange` says `UNAVAILABLE` when the machine has no OpenSSL 3.5 or later on its `PATH`, as on most Windows installs; that does not fail the run.

## 7. Walkthrough, browser-session mode (Chrome, then Firefox or Edge)

Use the [walkthrough checklist](#walkthrough-checklist) below, in a normal window, in each browser.

## 8. Moving a deployment made with an earlier version of this guide

Before ADR-0033, this guide deployed the Web in bearer mode. Since then, a production bearer build fails unless it is acknowledged, so move such a deployment to the cookie session. This follows the [switch procedure](browser-sessions.md#switch-and-rollback-single-instance): the API first, then the Web.

1. Pick a new `REVISION` (step 0), and on Render deploy that commit with **Manual Deploy → Deploy a specific commit**. Wait as described under [Render overlaps deploys](#3-render-api-gives-api_origin).
2. On Render, under **Environment**: set `KEYNEST_BROWSER_ORIGIN` = `WEB_ORIGIN` if it isn't there, and delete `KEYNEST_BROWSER_SESSION_ENABLED` (or set it to `true`). Keep `KEYNEST_CORS_ALLOWED_ORIGINS`. Choose **Save and deploy**, then wait again.
3. On Vercel, under **Settings → Environment Variables**, delete `KEYNEST_SESSION_TRANSPORT` and, if present, `KEYNEST_BEARER_BUILD`. Under **Settings → General**, check that the Node.js version is 22.x or later.
4. Redeploy the Web at the new `REVISION` (step 4.1 and 4.2), then sign in again: sessions from the bearer build don't carry over.
5. Run the checker (step 6) and the [walkthrough checklist](#walkthrough-checklist), including the browser-session lines.

## 9. Roll back to the bearer, and check the rollback

This follows the [rollback procedure](browser-sessions.md#switch-and-rollback-single-instance): the API first, then the Web.

1. Keep one browser **signed in** with the browser-session build. Don't close it, don't clear its cookies, and don't use that tab again until step 9.6.
2. On Render, set `KEYNEST_BROWSER_SESSION_ENABLED` = `false`. Keep `KEYNEST_BROWSER_ORIGIN` and `KEYNEST_CORS_ALLOWED_ORIGINS`. Choose **Save and deploy**. When the new instance starts, its log should show `Browser sessions are disabled: revoked N browser sessions and M bootstrap bindings.`, with N of at least 1.
3. Right away, on Vercel, set `KEYNEST_SESSION_TRANSPORT` = `bearer` and `KEYNEST_BEARER_BUILD` = `script-readable-session` (a production bearer build needs this acknowledgement since ADR-0033, and its pages show a note), and redeploy the Web (step 4.1 and 4.2). Until this deploy is live, the browser-session build can't sign in. That is expected.
4. When the Render deploy from step 9.2 has been **Live** for two minutes, use **Manual Deploy → Restart service** once. Any browser session the old instance created during the overlap is revoked by this second flag-off start.
5. In a fresh window, sign in with the bearer build. Check that your items are intact.
6. Switch on again: on Render, delete `KEYNEST_BROWSER_SESSION_ENABLED` (or set it to `true`), **Save and deploy** and wait; then on Vercel, delete `KEYNEST_SESSION_TRANSPORT` and `KEYNEST_BEARER_BUILD`, and redeploy the Web. Then, in the browser you kept from step 9.1, open DevTools → **Application** → **Cookies** and confirm that `__Host-keynest-session` is still there. If it is gone, the check proves nothing; start step 9 again. Reload that tab **without signing in**. It must ask you to sign in, because its old cookie was revoked.
7. Stay in browser-session mode, which is the default.

## 10. Record the evidence in #278

Post one comment with:
- **What you ran:** `REVISION`, the date and time in UTC, and both checker reports. Replace the hostnames with `WEB_ORIGIN` and `API_ORIGIN` if you want to keep them private.
- **Browsers:** each browser and version, and the operating system.
- **Walkthrough:** pass or fail for every checklist line, in both modes.
- **Rollback:** the revocation log line from step 9.2 (it holds counts only), and the result of step 9.6.

Never include passwords, setup tokens, cookie values, CSRF values, vault keys or database credentials.

## 11. Follow `main` automatically

After this step, every merge to `main` updates both Render and Vercel, and nobody runs the command line. The proxy is a [routing rule](https://vercel.com/docs/routing/project-routing-rules) of the Vercel project instead of a line in the exported `vercel.json`, so your Render hostname still stays out of the repository.

It works for a project that already deploys `main` from Git, and for the command-line project from step 2. With the command-line project, connect Git last: without the rule, the next merge puts a site online that can't reach the API.

1. **Add the proxy as a routing rule.** In the Vercel project, under **CDN → Routing Rules**, add one rule:
   - **Name:** `Keynest API`;
   - **Path:** choose **Regex**, enter `^/api/v1/(.*)$`, and turn **Case Sensitive** on;
   - **Rewrite** to `API_ORIGIN/api/v1/$1`;
   - **Set response headers:** `x-vercel-enable-rewrite-caching` = `0`, `Vercel-CDN-Cache-Control` = `no-store` and `Cache-Control` = `no-store`.

   Only for [agent tools](../architecture/decisions/ADR-0044-read-only-agent-tools.md), add a second rule in the same way, with the path `^/\.well-known/oauth-authorization-server$` and a rewrite to `API_ORIGIN/.well-known/oauth-authorization-server`. Without it, AI agents can't find out how to connect.

   Save it, but don't publish yet. If you add the rule through Vercel's API or a connector instead of the dashboard, use this regex form too. Tried there, the `/api/v1/:path*` form didn't fill in the path, and even `/api/v1/tools/health` answered `401`.
2. **Test the staged rule.** Vercel serves it at its own preview address, which only you can open while signed in to Vercel. There, `/api/v1/tools/health` must answer `"status":"ok"` as JSON.
3. **Leave branch previews out.** Add a condition to the rule: the **host** equals `WEB_ORIGIN` without `https://`. Otherwise every branch preview reaches the API too, at an address the API doesn't accept, so nobody could sign in there anyway. With the condition, the staged address shows the Web page again instead of JSON.
4. **Publish.** It takes effect at once, without a deploy. Run the checks in [step 4.3](#4-vercel-with-the-api-proxy) on `WEB_ORIGIN`. If one fails, delete the rule and publish again.

   With the command-line project, also check that API responses no longer have a `cdn-cache-control` header. The exported `vercel.json` adds that header and the rule doesn't, so a response without it came through the rule. If the header is still there, don't connect Git.
5. **On Render,** set `KEYNEST_BROWSER_ORIGIN` and `KEYNEST_CORS_ALLOWED_ORIGINS` to `WEB_ORIGIN` if they hold another address, and choose **Save and deploy**. Set **Auto-Deploy** to **On Commit**. Changing the address has two effects:
   - sign-in stops working at the old address, and you sign in again at the new one;
   - passkeys belong to the old address and don't work at the new one. Sign in with the password, and an authenticator or recovery code if the account asks for one, then add new passkeys.
6. **Connect Git,** only if the project isn't connected yet. Under **Settings → Git**, connect `JordyNicholas/Keynest` and check that the production branch is `main`. If this project exists only for the test, choose **Only build production** under **Settings → Build and Deployment → Ignored Build Step**. Vercel deploys at the next merge.
7. **After the next merge,** check that Vercel's production deployment and Render's live deploy show the same commit. Then run the checks in step 4.3 again and sign in.

**The two services don't switch together.** Vercel's build takes about half a minute, and Render's takes three to five. So for a few minutes after a merge, the new Web talks to the old API, and a page that needs a new API route can fail. Wait until Render shows **Live**, then two more minutes, as in [Render overlaps deploys](#3-render-api-gives-api_origin). Every merge restarts the API, documentation-only ones too.

**During a test that needs one revision,** such as the ingress evidence or the [policy help success test](../design/ai/policy-help-success-test.md), merge nothing into `main`. `REVISION` is the commit both services show. Changing a variable on Render restarts the API at that same commit if you choose **Save and deploy**.

**Redeploying the Web** then means **Deployments → Redeploy** on the latest production deployment in Vercel, for example after changing an environment variable in step 9.

**To undo it:** delete or disable the routing rule and publish. The site keeps following `main`, but without an API. To go back to one fixed revision, set **Auto-Deploy** on Render to **Off**, use the command-line project from steps 2 and 4, and set the two Render addresses back to that project's domain. If you connected that project to Git, disconnect it first under **Settings → Git**. Don't roll the API back past a database migration.

### A public address

A project that also serves a public page puts the test sign-in in front of anyone who visits it. Before you publish the rule there, know that:

- **Nobody can claim the instance** once step 5 is done: `WEB_ORIGIN/api/v1/auth/bootstrap` must answer `"open":false`. If it says `true`, create the owner first.
- **Nobody can create an account by email** while no mail server is set up, which is the case here.
- **Vault data still needs a sign-in.** `WEB_ORIGIN/api/v1/vault/items` must answer `401`.
- **Visitors can block your sign-in for a short time.** All visitors share the same few rate-limit buckets (see the known limits). About ten people opening the sign-in form within a minute, or five wrong passwords for your email, make everyone wait for up to a minute.

Keep it to synthetic data, as everywhere in this guide.

## Walkthrough checklist

Run every line in each browser. Lines marked **(cookie)** apply only to the browser-session build.

1. The home page loads, and the browser console shows no Content-Security-Policy errors. To check: open DevTools, then **Console**.
2. Sign-in with a **wrong** password shows a generic error that does not reveal whether the email exists. Sign-in with the right password works.
3. **(cookie)** DevTools → **Application** → **Cookies** shows one `__Host-keynest-session` cookie, marked `Secure` and `HttpOnly`, with `SameSite` set to `Lax`. **Local Storage** and **Session Storage** hold no Keynest token.
4. Add an item with a generated password. Reveal it, then hide it. Edit its name. Delete it.
5. Add three items. Export the Vault to a `.keynest` file. Delete one item. Restore the file and confirm the item is back.
6. Open a second tab and make sure it is signed in. In bearer mode each tab signs in on its own, so sign in there too. Change the account password in the first tab:
   - **(bearer)** The other tab must ask you to sign in again when you reload it or take your next action there.
   - **(cookie)** Both tabs must stay signed in.

   In both modes, the old password must be refused.
7. Use **Sign out all devices**. Every tab must return to the home page or the sign-in page. In bearer mode, other tabs do so when you reload them or take your next action there.
8. In a private or incognito window, open `WEB_ORIGIN/vault` without signing in. It must ask you to sign in.
9. Leave the app idle for 20 minutes or more, so Render sleeps, then reveal an item. It may be slow, but it must work after signing in again if asked.

Anything that fails: note the line, the browser and what you saw, and leave out secrets. Each failure gets its own issue.

To re-test the fixes for the wake-up sign-in (#467), the passphrase save prompt (#466) and session failures on Vault actions (#435), and to confirm the keyring stays off here, use the [re-test checklist](test-deployment-retest.md). It gives each case's requirements, inputs, steps and expected result.

## Known limits of this test setup

These are properties of the free hosting choice, not Keynest defects. They are listed so you can read the results correctly.

- **Sleep.** Render's free instance sleeps after 15 idle minutes and takes one to three minutes to wake. If you sign in while it wakes, the sign-in form says Manager is starting up and waits for it (#467). It waits for at most 100 seconds. When Render's own page answered before your password reached the API, the form signs in by itself once the API answers. Otherwise, for example after a gateway error (502 or 504), it asks you to sign in again, because the first attempt may have reached the API.
- **Memory.** It has 512 MB, so password hashing is limited to one at a time.
- **Email.** Render's free tier blocks SMTP, so only the first-owner account works. Additional accounts can't be activated by email.
- **Rate limiting.** Behind Vercel and Render, Keynest cannot see each visitor's real address, because the Vercel ranges aren't fixed. It sees Render's proxy addresses instead, so all visitors share a small number of rate-limit buckets, and direct `API_ORIGIN` traffic shares them too.
- **Database certificate.** `sslmode=require` doesn't verify Supabase's certificate, so a network attacker between Render and Supabase could intercept the connection. Verifying it needs Supabase's CA certificate inside the API image, which is out of scope for a synthetic-data test.
- **Paused database.** Supabase pauses free projects after a period of inactivity. Unpause it in the dashboard before a session; the API fails its health check until then.
- **Overlapping deploys.** Render runs old and new instances side by side for about a minute; step 3 explains how this guide works around it.
- **Health endpoint.** Render's health check reaches `/actuator/health/readiness` directly on `API_ORIGIN`, which is public on this setup.
- **Direct API access.** `API_ORIGIN` is reachable directly as well as through Vercel. Browser-session Origin checks still apply there.

## Tearing it down

1. Delete the Render service and the Vercel project.
2. Delete the Supabase project.
3. Destroy the offline copy of the vault key.
4. Delete the local `keynest-vercel-stage` folder next to your checkout.
