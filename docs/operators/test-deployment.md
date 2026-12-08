# Private test deployment: Vercel, Render and Supabase

This guide sets up a **private test deployment** of Keynest and uses it to gather the real-HTTPS evidence for #278 and the human browser walkthrough.

- Manager Web runs on Vercel.
- Manager API runs on a free Render web service.
- PostgreSQL runs on Supabase.
- Vercel forwards `/api/v1` to Render, so the browser sees **one origin**. Browser sessions (#413) need that.

This is not a public release. Use synthetic test data only: no real passwords, no real accounts. Don't share the URL. Keep the walkthrough account to yourself.

Run the commands from the repository root on your own computer unless a step says otherwise. You need Git, `tar`, Node.js 22 (the version CI uses), Python 3.10 or later, OpenSSL and the [Vercel CLI](https://vercel.com/docs/cli) (`npm i -g vercel`). You enter every secret yourself, in the provider dashboards. Never paste one into an issue, a commit or a chat.

## What you'll have at the end

| Name in this guide | Example | Where it comes from |
| --- | --- | --- |
| `WEB_ORIGIN` | `https://keynest-test.vercel.app` | Your Vercel project's production domain (step 3) |
| `API_ORIGIN` | `https://keynest-api-test.onrender.com` | Your Render service URL (step 2) |
| `REVISION` | 40-character commit SHA | `git fetch origin && git rev-parse origin/main`, once, at the start |

Deploy the same `REVISION` to Render and Vercel, and build the same one locally for the checker. If you move to a newer commit later, redeploy both and rerun the checks.

## 1. Supabase (database)

1. Create a **new, empty** project. Flyway baselines a non-empty `public` schema, which would skip the first migration.
2. Under the project's API settings, turn the **Data API off**. Keynest talks to PostgreSQL over JDBC only. With the Data API on, Supabase's default grants on `public` tables could expose Keynest's tables, including ciphertexts, password hashes and session digests, over HTTP. After saving, reopen the setting and check that it still reads as disabled.
3. Open **Connect**, choose the **Session pooler** (port 5432, IPv4), and note:
   - the host;
   - the user, which looks like `postgres.<project-ref>`;
   - the database password.
4. Pick a region close to the Render region you'll choose.

## 2. Render (API)

1. Create a **Web Service** from your GitHub repository with these settings:
   - **Branch:** `main`.
   - **Auto-Deploy:** **Off**. Otherwise every merge to `main` restarts the API mid-test with code the Web doesn't match.
   - **Runtime:** Docker.
   - **Dockerfile path:** `deploy/Dockerfile.api`.
   - **Root directory:** the repository root.
   - **Instance type:** Free.
   - **Health check path:** `/actuator/health/readiness`.
2. Set these environment variables. Mark the ones with secret values as secret.

   | Variable | Value |
   | --- | --- |
   | `SPRING_PROFILES_ACTIVE` | `docker,prod` |
   | `KEYNEST_JDBC_URL` | `jdbc:postgresql://<pooler-host>:5432/postgres?sslmode=require` |
   | `KEYNEST_DB_USER` | `postgres.<project-ref>` |
   | `KEYNEST_DB_PASSWORD` | the Supabase database password (secret) |
   | `KEYNEST_VAULT_KEY_HEX` | output of `openssl rand -hex 32` (secret) |
   | `KEYNEST_VAULT_KEY_ID` | `vault-v1` |
   | `KEYNEST_CORS_ALLOWED_ORIGINS` | your `WEB_ORIGIN`, exactly, with no trailing slash |
   | `KEYNEST_PASSWORD_HASHING_MAX_CONCURRENT` | `1` (each password hash uses 64 MiB) |
   | `JAVA_TOOL_OPTIONS` | `-XX:-HeapDumpOnOutOfMemoryError -XX:-CreateCoredumpOnCrash -XX:+DisableAttachMechanism -XX:ErrorFile=/dev/null -XX:MaxRAMPercentage=40` |

   About these values:
   - **Vault key.** Keep a copy of the vault key offline. Without it, the stored items can't be read.
   - **`JAVA_TOOL_OPTIONS`** replaces the Dockerfile value, so the flags it already sets are repeated.
   - **`sslmode=require`** encrypts the database connection but doesn't verify Supabase's certificate. That is acceptable for synthetic data only; see the known limits.
   - **`KEYNEST_CORS_ALLOWED_ORIGINS`** is needed even though the browser sees one origin. Vercel forwards the browser's `Origin` to Render, where it looks like a cross-origin call.
3. Deploy `REVISION`: **Manual Deploy → Deploy a specific commit**. Wait until `API_ORIGIN/actuator/health/readiness` returns `{"status":"UP"}`. The first start on the free instance can take several minutes.

**Render overlaps deploys.** Every deploy, including one that only changes an environment variable, starts the new instance and keeps the old one serving until the new one is healthy. It then stops the old one about 60 seconds later. The browser-session procedure assumes one instance at a time. So after every Render deploy in this guide:
- wait until the deploy shows **Live**, then **two more minutes**;
- don't sign in or use the app during that time.

## 3. Vercel (Web) with the API proxy

The repository's own Vercel setup deploys `main` with no proxy. This test needs its **own** project, deployed only from the command line.

1. **Stage the revision** in a folder outside the repository, and add the proxy to its `vercel.json`. Run from the repository root:

   ```sh
   rm -rf ../keynest-vercel-stage && mkdir ../keynest-vercel-stage
   git archive REVISION | tar -x -C ../keynest-vercel-stage
   python3 scripts/vercel_proxy_config.py --stage ../keynest-vercel-stage --api-origin API_ORIGIN
   ```

   The staged folder holds exactly `REVISION`, with one changed file: its `vercel.json`. The tool changes three things there:
   - a rewrite of `/api/v1/*` to Render, ahead of the single-page fallback;
   - the Web security headers apply to every path except `/api/v1`, so API responses keep the API's own, stricter headers;
   - headers that stop Vercel's CDN from caching any API response, and tell browsers not to store API responses where the API doesn't say so itself.

   Your Render hostname exists only in that folder and in the Vercel project, never in the repository.
2. **Link the folder** to a Vercel project, from inside it:

   ```sh
   cd ../keynest-vercel-stage
   vercel link
   ```

   The first time, create a **new** project, for example `keynest-test`. Don't pick the repository's existing project, and don't connect the new one to Git. Keep **Root Directory** as `./`. On later runs, choose the existing `keynest-test` project.
3. In the `keynest-test` project's **Settings → Environment Variables**, set the following for Production:
   - `KEYNEST_SESSION_TRANSPORT` = `bearer`;
   - **no** `KEYNEST_API_BASE_URL`, so the build uses the same-origin `/api/v1`.
4. **Deploy**, still inside the staged folder:

   ```sh
   vercel deploy --prod
   ```

   `WEB_ORIGIN` is the project's **production domain** (Settings → Domains), not the per-deployment URL the CLI prints. Origin and CORS checks match the production domain only.

   "Redeploy the Web" later in this guide means repeating steps 1, 2 and 4. Always restage, so the upload is exactly `REVISION`.
5. **Check the proxy.** It must be the API that answers, with no CDN caching. Run this three times:

   ```sh
   curl -sI WEB_ORIGIN/api/v1/tools/health
   ```

   Every response must show:
   - `content-type: application/json`;
   - exactly one `content-security-policy`, equal to `default-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'none'`;
   - a `cache-control` containing `no-store`;
   - no `x-vercel-cache: HIT`.

   Also run `curl -sI WEB_ORIGIN/api/v1/vault/items`. It must answer `401`, with the same API policy and exactly one `cache-control`, containing `no-store`.

   Then `curl -sI WEB_ORIGIN/` must show the Web's policy instead (`frame-ancestors 'none'; object-src 'none'; …`).

   If the API response is HTML, shows the Web's policy, or shows two policies, the proxy configuration wasn't applied as the tool intends. Stop and report what you saw.

## 4. First owner

1. Within 60 minutes of the API's latest start, open the Render logs and find the line with `KEYNEST SETUP TOKEN`. If more than an hour has passed, restart the service and look again.
2. Open `WEB_ORIGIN/setup`, paste the token and create the owner with a test email address and a new test password.

## 5. Ingress evidence, bearer mode

Build the same Web locally so the checker can compare it with what Vercel serves:

```sh
git checkout REVISION
npm ci --prefix apps/manager-web
KEYNEST_SESSION_TRANSPORT=bearer npm run build --prefix apps/manager-web
python3 scripts/check_https_ingress.py --probe --web-url WEB_ORIGIN/ --api-url WEB_ORIGIN/api/v1 --web-build apps/manager-web/dist/manager-web/browser --revision REVISION
```

On Windows, set `KEYNEST_SESSION_TRANSPORT` first, with `set` in cmd or `$env:` in PowerShell. Save the checker's report.

## 6. Walkthrough, bearer mode (Chrome, then Firefox or Edge)

Use the [walkthrough checklist](#walkthrough-checklist) below, in a normal window, in each browser.

## 7. Switch to browser sessions

This follows the [single-instance switch procedure](browser-sessions.md#switch-and-rollback-single-instance).

1. On Render, add:
   - `KEYNEST_BROWSER_ORIGIN` = `WEB_ORIGIN`;
   - `KEYNEST_BROWSER_SESSION_ENABLED` = `true`.

   Keep `KEYNEST_CORS_ALLOWED_ORIGINS` as it is. Choose **Save and deploy**, not "Save, rebuild, and deploy", so Render reuses the `REVISION` build. Then wait as described under [Render overlaps deploys](#2-render-api).
2. On Vercel, set `KEYNEST_SESSION_TRANSPORT` = `browser-cookie` and redeploy the Web (step 3).
3. Run the checker again with a local build made with `KEYNEST_SESSION_TRANSPORT=browser-cookie`, and save the report.
4. Run the [walkthrough checklist](#walkthrough-checklist) again in both browsers, including the browser-session lines.

## 8. Roll back, and check the rollback

This follows the [rollback procedure](browser-sessions.md#switch-and-rollback-single-instance): the API first, then the Web.

1. Keep one browser **signed in** with the browser-session build. Don't close it, don't clear its cookies, and don't use that tab again until step 6.
2. On Render, set `KEYNEST_BROWSER_SESSION_ENABLED` = `false`. Keep `KEYNEST_BROWSER_ORIGIN` and `KEYNEST_CORS_ALLOWED_ORIGINS`. Choose **Save and deploy**. When the new instance starts, its log should show `Browser sessions are disabled: revoked N browser sessions and M bootstrap bindings.`, with N of at least 1.
3. Right away, on Vercel, set `KEYNEST_SESSION_TRANSPORT` = `bearer` and redeploy the Web. Until this deploy is live, the browser-session build can't sign in. That is expected.
4. When the Render deploy from step 2 has been **Live** for two minutes, use **Manual Deploy → Restart service** once. Any browser session the old instance created during the overlap is revoked by this second flag-off start.
5. In a fresh window, sign in with the bearer build. Check that your items are intact.
6. Switch on again: repeat steps 7.1 and 7.2. Then, in the browser you kept from step 1, open DevTools → **Application** → **Cookies** and confirm that `__Host-keynest-session` is still there. If it is gone, the check proves nothing; start step 8 again. Reload that tab **without signing in**. It must ask you to sign in, because its old cookie was revoked.
7. Roll back again (steps 8.2 to 8.4) to finish in bearer mode, or stay in browser-session mode if you prefer.

## 9. Record the evidence in #278

Post one comment with:
- **What you ran:** `REVISION`, the date and time in UTC, and both checker reports. Replace the hostnames with `WEB_ORIGIN` and `API_ORIGIN` if you want to keep them private.
- **Browsers:** each browser and version, and the operating system.
- **Walkthrough:** pass or fail for every checklist line, in both modes.
- **Rollback:** the revocation log line from step 8.2 (it holds counts only), and the result of step 8.6.

Never include passwords, setup tokens, cookie values, CSRF values, vault keys or database credentials.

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

## Known limits of this test setup

These are properties of the free hosting choice, not Keynest defects. They are listed so you can read the results correctly.

- **Sleep.** Render's free instance sleeps after 15 idle minutes and takes about a minute to wake.
- **Memory.** It has 512 MB, so password hashing is limited to one at a time.
- **Email.** Render's free tier blocks SMTP, so only the first-owner account works. Additional accounts can't be activated by email.
- **Rate limiting.** Behind Vercel and Render, Keynest cannot see each visitor's real address, because the Vercel ranges aren't fixed. It sees Render's proxy addresses instead, so all visitors share a small number of rate-limit buckets, and direct `API_ORIGIN` traffic shares them too.
- **Database certificate.** `sslmode=require` doesn't verify Supabase's certificate, so a network attacker between Render and Supabase could intercept the connection. Verifying it needs Supabase's CA certificate inside the API image, which is out of scope for a synthetic-data test.
- **Paused database.** Supabase pauses free projects after a period of inactivity. Unpause it in the dashboard before a session; the API fails its health check until then.
- **Overlapping deploys.** Render runs old and new instances side by side for about a minute; step 2 explains how this guide works around it.
- **Health endpoint.** Render's health check reaches `/actuator/health/readiness` directly on `API_ORIGIN`, which is public on this setup.
- **Direct API access.** `API_ORIGIN` is reachable directly as well as through Vercel. Browser-session Origin checks still apply there.

## Tearing it down

1. Delete the Render service and the Vercel project.
2. Delete the Supabase project.
3. Destroy the offline copy of the vault key.
4. Delete the local `../keynest-vercel-stage` folder.
