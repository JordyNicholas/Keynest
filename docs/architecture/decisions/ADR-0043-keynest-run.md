# ADR 0043 — `keynest run`: a command that starts with chosen Vault secrets

## Status

**Proposed** — December 31, 2026 (America/Sao_Paulo). It is step 3 of the [AI plan](ADR-0038-ai-plan.md) (owner decision D37) and roadmap item C8, and it carries the [ADR-0020](ADR-0020-agent-trust-boundaries.md) amendment that owner decision D4 asks for first. It authorizes no implementation until the owner accepts it. It is a new feature and a security update, so each build step also needs the owner's yes before it merges.

## Context

### The problem

A deploy script or a CI job needs a database password or an API token. Today a Keynest owner has two ways to give it one, and both are poor:

- **Copy the secret** into an `.env` file or the CI service's settings. The copy goes stale at the next rotation, and nobody can see who reads it.
- **Sign in from the script.** `POST /auth/login` gives a bearer for seven days that can read, change, export and delete the whole Vault. With two-step sign-in on, a script can't do it alone.

Other managers solve this with a command that fetches a few secrets with a limited token and starts the program with them in its environment: [`op run`](https://www.1password.dev/cli/reference/commands/run) in 1Password and [`bws run`](https://bitwarden.com/help/secrets-manager-cli) in Bitwarden.

### What exists to build on

| Fact | Where |
| --- | --- |
| Every route is listed with who may call it, and anything unlisted is refused | `RouteAccessCatalog` |
| A bearer used from a browser page is refused while browser sessions are on | `BrowserCredentialBoundaryFilter`, ADR-0033 §1 |
| A reveal checks the owner, the item's kind and the rollback anchor before it opens an item | `VaultService.reveal` |
| A step can ask for the password again, with a code or passkey made for that step only | `BrowserUnlockService`, ADR-0033 §2, ADR-0034 |
| A secret outside the items is sealed under the owner's data key, bound to its row, and moved when that key rotates | `SavedAiKeySecrets`, ADR-0041 §3 |
| Java 21 is the API's language, and its standard tools can build a program that carries its own Java | `jlink`, `jpackage` |

## Decision

### 1. What the owner gets

1. In Manager Web, under **Account settings → Run tokens**, the owner presses **New token**, names it ("Website deploy"), picks items, gives each one a variable name (`DATABASE_PASSWORD`), chooses when it expires, and proves the account password, with a code or passkey when two-step sign-in is on. Keynest shows the token once.
2. On the machine that runs the job, they set two values and put `keynest run --` before the command:

   ```powershell
   $env:KEYNEST_URL = "https://keynest.example.com"
   $env:KEYNEST_TOKEN_FILE = "$HOME\keynest-deploy.token"
   keynest run -- npm run deploy
   ```

3. Keynest reads the current secrets, starts the command with them in its environment and ends with the command's own exit code. After a password is rotated in the Vault, the next run gets the new one.

It is for people and CI. **A token given to an AI agent gives that agent every secret the token covers**, because Keynest can't stop a command from printing its environment. The guide says so. Agents get access without secrets through steps 4 and 5 of the AI plan.

### 2. What is amended, and what stands

| Rule today | Amendment |
| --- | --- |
| ADR-0020: "Opaque scoped PATs could be a separate non-MCP integration … defer rather than invent a second credential system now" | One kind of token is allowed now, the run token in §3, for one route. It isn't an agent grant, and no MCP or later agent surface may accept it |
| ADR-0020: the first surface is read-only policy rules and status, with no reveal | That still holds for agents. The run route returns secrets to a program that the owner gave a token to |
| ADR-0020: durable redacted record of grants and operations | Applies: §6 records each use in the transaction that reads the secrets |
| ADR-0033 §2: a browser session reveals 10 passwords in 5 minutes before asking for the password | Unchanged for sessions. A run token has its own limits in §4 |
| Threat model: a signed-in session is the only way to read a Vault secret | A second way, limited to the items the owner put in the token |

**Still forbidden:** a token that can change anything, list or search the Vault, export, manage the account or make another token; a token without an expiry; the owner's saved AI key in a run (ADR-0041 §2); and a secret or token in a log, an event, an error or a URL.

### 3. The run token

- **It covers chosen items,** 1 to 25 of them, each with one variable name. It never covers "every API token" or a whole Vault, because such a token would silently gain each item added later. ADR-0038 allowed either; this picks the narrower.
- **Only the item's secret is returned,** not its name, address or username. A username isn't secret, so the owner can set it as an ordinary variable.
- **Three kinds of item qualify:** website passwords, API tokens and backup passphrases. Authenticator keys and recovery codes don't. ADR-0031 keeps second factors apart from passwords, and a script holding both would undo that.
- **Variable names** match `[A-Z_][A-Z0-9_]{0,63}` and are different within a token. Capitals only, because Windows treats `Path` and `PATH` as one. Names starting with `KEYNEST_`, and a short list that changes how programs load or start (such as `PATH`, `LD_PRELOAD`, `NODE_OPTIONS` and `JAVA_TOOL_OPTIONS`), are refused.
- **It expires.** The owner chooses 1, 7, 30 (the default) or 90 days. Nothing extends a token.
- **It can't be edited.** A different set of items needs a new token, so a copy that leaked earlier never gains anything. An owner can have 20 at once.
- **Form:** `keynest_run_` and 43 characters that encode 32 random bytes. The prefix lets people and secret scanners recognize one. The database holds only its SHA-256 digest, which is enough for a value this random.

**Storage.** One table, `run_tokens` (migration V34, or the next free number): token ID, owner, digest, `sealed_details`, `row_version`, created, expiry, last use and number of uses. The name, the variable names and the item IDs are together in `sealed_details`, a Seal v2 envelope under the key `VaultKeys` picks for the owner, with this AAD:

```
"keynest:run-token:v1" || ownerId (16) || tokenId (16) || digest (32) || expiresAt (8, epoch seconds) || rowVersion (8, BE)
```

This does two jobs with no new cryptography. Someone who reads the database doesn't learn that an item is called `STRIPE_LIVE_KEY`, which ADR-0035 already hides elsewhere. And someone who can write to it but lacks the vault keys can't add a token, give one more items, move it to another owner or make it last longer: the envelope no longer opens and the token is refused. They can delete a token, or put back one the owner revoked, as they can today with a session (§9).

Creating one is refused while the vault key is the public demo key, or while the keyring is on but not yet writing with data keys, as for saved AI keys. The data key reseal moves these rows too, and a retiring key is kept while a token uses it.

### 4. Using a token

`POST /api/v1/run/secrets`, with `Authorization: Bearer keynest_run_…` and an empty body, answers `no-store`:

```json
{"token": {"name": "Website deploy", "expiresAt": "2027-01-30T12:00:00Z"},
 "secrets": [{"name": "DATABASE_PASSWORD", "value": "…"}]}
```

- **A new kind of route.** `RouteAccessCatalog` gains the access level `RUN_TOKEN`, and this is the only route that has it. The central filter accepts a run token there and nothing else: no session bearer, no cookie. Everywhere else a run token is an unknown bearer and gets the usual `401`. Tests walk the whole catalog both ways.
- **Never from a web page.** A request with `Origin` or `Sec-Fetch-Site` is refused, whether browser sessions are on or off.
- **Every check runs on every use,** in one transaction: the switch, the token, its expiry, that its owner may still sign in, and for each item what a reveal checks. Nothing is cached, so a revoked token fails at its next use. A run already past the check may finish.
- **All or nothing.** If any item is in Recently deleted, gone, or can't be opened, the answer is `409 RUN_SECRET_UNAVAILABLE` with the variable names affected and no secret at all. A command must not start with half its settings.
- **Limits.** The route joins the rate-limited `POST` routes, counted per client address (30 a minute by default). Each token also has its own limit, 30 uses a minute across all addresses, in the same shared table.
- **An unknown, expired or revoked token** gets the same `401`, so the answer doesn't say which.

### 5. Making, seeing and ending tokens

- **Making one** needs a browser session, the account password, and a code or passkey if two-step sign-in is on. A recovery code isn't taken. The proof is for this one token: nothing stays unlocked. A passkey challenge gets its own purpose, `RUN_TOKEN`. This matters because a token outlives the session that made it, so a stolen session alone must not be enough.
- **The page lists** each token's name, items and variable names, creation, expiry, last use and number of uses. It never shows the token again. **Revoke** needs only the session, because it reduces risk.
- **Everything that signs the owner out elsewhere also ends their tokens,** in the same transaction: changing the password, **Sign out everywhere**, and turning two-step sign-in on. The dialogs say how many tokens will end. An owner who thinks someone got in shouldn't have to remember a second list. The cost is that CI needs new tokens after a password change.
- **Also deleted:** expired tokens, by an hourly job; all of them, by the compromise procedure and by the script a database restore requires (`invalidate-restored-authority.sql`), since a restore could bring back a revoked one; and one owner's, by the two `remove-second-factor` scripts, which end that owner's sessions.
- **Routes:** `GET` and `POST /api/v1/account/run-tokens`, and `POST /api/v1/account/run-tokens/{id}/revoke`. Listing and revoking work whatever the switch says.
- **Exports** (`.keynest` files) never contain tokens.

**The switch:** `KEYNEST_RUN_TOKENS_ENABLED`, default `false`. It also needs browser sessions, because tokens are made there. ADR-0038 keeps this off by default until the independent security review in M3.

### 6. The record

- Events `RUN_TOKEN_CREATE`, `RUN_TOKEN_REVOKE` and `RUN_TOKEN_USE` carry the outcome, the owner and the token's ID, in a new column `run_token_id`. Never the token, its name, a variable name, an item or a secret.
- Events can be dropped under load (ADR-0027 §7). So the transaction that reads the secrets also writes the token's last use and count, and if that can't be saved, no secret is returned.
- **Recent activity** shows creations and revocations. Uses stay out of that list, so a busy CI job can't push a reveal off it. They are on the token's own row.

### 7. The command

`keynest run [options] -- command [arguments]`

| Topic | What it does |
| --- | --- |
| Address | `KEYNEST_URL`. `https` only, except on the same machine (`localhost`, `127.0.0.1`, `::1`). Redirects aren't followed |
| Token | `KEYNEST_TOKEN`, or a file named by `KEYNEST_TOKEN_FILE` or `--token-file`. With neither, at a terminal, it asks and hides what is typed. There is no `--token` option, because arguments show in process lists and shell history. On Linux and macOS a token file that other users can read is refused |
| Own certificate authority | `KEYNEST_CA_FILE`, a PEM file, for self-hosters. Certificate checks can't be turned off |
| The command's environment | Everything it would have had, plus the secrets, minus `KEYNEST_TOKEN` and `KEYNEST_TOKEN_FILE`. A secret replaces a variable with the same name, and one line on the error output names it |
| When Keynest can't be reached, or refuses | The command doesn't start. Nothing is cached or written to disk |
| Exit code | The command's own. `125` when Keynest fails, `126` when the command can't be started and `127` when it isn't found, as Docker does |
| Ctrl+C and stop signals | The command gets them, and `keynest` waits for it to end |
| Messages | To the error output, naming variables but never values |

**Hiding secrets in the output.** At a terminal the command gets the terminal directly, so colors, prompts and progress bars work. When its output is captured, as in CI logs, Keynest passes it through and replaces each exact secret of 8 characters or more with `[hidden by Keynest]`. This catches the common accident, a debug line that prints the environment into a stored log. It isn't a barrier: an encoded, split or shortened secret passes, and so does one written to a file. `--no-masking` turns it off for output that must pass unchanged. 1Password's command also hides by default.

**Windows.** `npm`, `yarn` and many others are `.cmd` files there, which Windows runs through `cmd.exe`, and its rules for quoting arguments [can be abused](https://kb.cert.org/vuls/id/123335). Keynest looks the command up through `PATH` and `PATHEXT`. It starts an `.exe` directly. For a `.cmd` or `.bat` it puts every argument in quotes and refuses one that quotes can't make safe (with `"`, `%` or a line break), saying which, instead of guessing. The Windows tests in build step 3 settle the exact list **[needs verification]**.

**Language and packaging.** Java 21, in a new module `apps/cli`, with nothing but the JDK's own library. Each release gets one zip per system (Windows, macOS and Linux) that carries a trimmed Java, so nobody installs Java first. A plain JAR is there for those who have it. Measured on the maintainer's Linux machine with a prototype: about 0.55 seconds from start to a finished command, a 21 MB compressed runtime and 40 MB unpacked.

| Option | For | Against |
| --- | --- | --- |
| **Java with its own runtime (chosen)** | The language, tests, analysis and release checks the project already has; no third-party code | A bigger download and half a second per run |
| Go | One small, fast file per system; what most such tools use | A third language with its own toolchain, scanning and upkeep for one small program |
| Node | Already used by Manager Web | Everyone needs Node, and it is no easier on Windows |

Files are published only on GitHub Releases, with checksums and provenance like the other assets. They aren't signed for Windows or macOS, so both are likely to warn at first start **[needs verification]**. Signing needs developer certificates in the owner's name.

### 8. Left out for now

- **Items chosen by kind,** or a token that can be edited (§3).
- **Signing in from the command.** It would need the password on every machine. A token is enough.
- **CI without a stored token,** where the CI service proves which job is running (OpenID Connect). It is better than a token and needs outgoing calls and a trust list, so it gets its own ADR if wanted.
- **Files instead of variables,** address limits per token, and proxies.

### 9. What risk is left

- **A stolen token reads its items until it expires or is revoked,** from anywhere, without the password or a code. This is the main cost of the feature. The owner limits it by the items they pick, the expiry and by watching the last use.
- **The started command has the secrets,** and so do the programs it starts. Other programs of the same user can read a process's environment, and an administrator can read everyone's. Whatever the command does with them is outside Keynest.
- **Java can't wipe them from memory.** The values stay in the `keynest` process until the command ends.
- **Someone who can write to the database** can bring back a revoked token that hasn't expired, if they kept its old row and the token itself. After a data key rotation the old row stops opening.
- **Whoever runs the server** can read these secrets, as they can the whole Vault (T06).

**Threat model, when built:** a new row for run tokens, which the owner rates with build step 1. T02 notes that a script in the page can't make one without the password. T11's log canary gains a token and its secrets. T16 says that a run token is not an agent grant.

## Tests

- **Where a token works:** every route in the catalog refuses it except one, and that one refuses sessions, cookies, browser pages and two credentials at once.
- **What it returns:** exactly its items; another owner's item can't be put in or read; each refused kind; all or nothing with a deleted, damaged, rolled-back or mismatched item; the new value after a rotation.
- **When it stops:** expiry to the second, revocation, password change, sign out everywhere, two-step turned on, the switch off, an account that may no longer sign in, the compromise procedure, both kinds of script, and a revocation racing a use.
- **Tampering:** a changed digest, expiry, owner, ID or version, details from another token, and a row written by hand. All refused.
- **Making one:** without the password, with a wrong or used code, a recovery code, a passkey made for another step, a bearer session, no CSRF value, too many tokens, items or names, and each refused name.
- **Keyring,** on PostgreSQL and H2: the reseal, a retiring key kept while a token uses it, going back a release and forward again, keyring off, and the demo key refused.
- **Record:** a use is counted before a secret is returned, and none is returned when it can't be. Events and logs at TRACE hold no token, name, variable or secret.
- **The command,** on real Linux, Windows and macOS runners: exit codes, stop signals, a missing command, `.cmd` files with difficult arguments, spaces and accents in paths, a secret with line breaks and quotes, a server that is down, slow, redirects or has a wrong certificate, a token file others can read, hiding a secret split across two writes, and that no message holds a secret or the token.

## Build order

1. **API:** the migration, tokens, routes, switch, events, reseal, scripts and tests. Security update (M-a to M-d).
2. **Manager Web:** the Run tokens page. New feature (M-a, M-b).
3. **The command:** `apps/cli`, tested on the three systems in CI. New feature (M-a, M-d).
4. **Release files and guides:** the zips, checksums and provenance, a user guide with PowerShell, Bash and GitHub Actions examples, the operator and API pages, and the amended ADRs. Release change (M-f).

Turning the switch off stops every token at once. Going back a release ignores the new table, and tokens work again after going forward, unless the old release retired the data key they used; the owner then makes new ones.

## Questions for the owner, with the maintainer's suggestions

1. **A token covers only the items you pick, for at most 90 days, and never an authenticator key or recovery codes.** Suggestion: yes.
2. **Changing your password, signing out everywhere or turning two-step sign-in on also ends your run tokens.** Suggestion: yes. It is the safe answer when you think someone got in. The cost is making new tokens for CI afterwards.
3. **The command is written in Java and downloads as one zip per system from GitHub, about 21 MB.** Suggestion: yes. It adds no new language. The cost is about half a second per run, and a Windows warning at first start because it isn't signed.
4. **Accept the design, off by default, built in the four steps above.** Suggestion: yes.

## References

- [ADR-0020](ADR-0020-agent-trust-boundaries.md), [ADR-0027](ADR-0027-shared-security-state.md) §7, [ADR-0031](ADR-0031-credential-kinds.md), [ADR-0033](ADR-0033-open-security-risks.md), [ADR-0034](ADR-0034-passkeys.md) §5, [ADR-0035](ADR-0035-metadata-sealing.md), [ADR-0038](ADR-0038-ai-plan.md), [ADR-0041](ADR-0041-saved-ai-keys.md) §3, [roadmap](../../contributing/project/roadmap.md) C8 and D4.
- 1Password [`op run`](https://www.1password.dev/cli/reference/commands/run) and Bitwarden [`bws run`](https://bitwarden.com/help/secrets-manager-cli), as read on December 31, 2026. Neither was tested.
- CERT/CC [VU#123335](https://kb.cert.org/vuls/id/123335) on passing arguments to Windows batch files, and OpenJDK's draft [Safer Process Launch](https://openjdk.org/jeps/8263697).
