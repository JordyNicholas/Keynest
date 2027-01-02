# ADR 0043 — `keynest run`: a command that starts with chosen Vault secrets

## Status

**Accepted** — December 31, 2026 (America/Sao_Paulo; #620, owner decision D43). It is step 3 of the [AI plan](ADR-0038-ai-plan.md) (owner decision D37) and roadmap item C8, and it carries the [ADR-0020](ADR-0020-agent-trust-boundaries.md) amendment that owner decision D4 asks for first. It is a new feature and a security update, so each of the four build steps also needs the owner's yes before it merges. **Built:** step 1, the API (migration V34), step 2, the page in Manager Web, step 3, the command in `apps/cli`, and step 4, its release files, the [user guide](../../manager/keynest-run.md) and the [operator guide](../../operators/run-tokens.md).

**Owner decision, December 31, 2026 (D43).** The maintainer summarized the design: a token reads only the items the owner picks, for at most 90 days; changing the password or signing out everywhere ends every token; someone who steals a token can read its items from anywhere until it expires or is revoked; it goes ahead of milestone 3 and the owner's own AI model in the plan; it stays off until turned on; and each of the four parts still needs the owner's yes. The maintainer suggested accepting it. The owner answered: "Accept the design".

**Amended by [ADR-0047](ADR-0047-agent-access-you-approve.md) (owner decision D48, January 2, 2027), once it is built.** The `keynest` command gains a second mode, `keynest helper`, with a session of its own. Run tokens stay as they are, and no agent surface accepts one.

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
| Java 21 is the API's language, and its standard tools can build a program that carries its own Java | `jlink` |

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
| ADR-0020: durable redacted record of grants and operations, and no privileged operation without it | Applies: §6 writes each creation, revocation and use in the same transaction |
| ADR-0027 §7: events are queued, never in the way of a request, and can be dropped | Except those three events: if one can't be written, the step doesn't happen |
| ADR-0033 §2: a browser session reveals 10 passwords in 5 minutes before asking for the password | Unchanged for sessions. A run token has its own limits in §4 |
| ADR-0034 §5: the steps a passkey challenge can be for | One more, making a run token |
| ADR-0041 §5: five wrong answers close the saved AI key confirmation | The count is shared with making a run token, so wrong answers there close it too |
| Today only a signed-in session can read a Vault secret | A second way, limited to the items the owner put in the token |

**Still forbidden:** a token that can change anything, list or search the Vault, export, manage the account or make another token; a token without an expiry; the owner's saved AI key in a run (ADR-0041 §2); and a secret or token in a log, an event, an error or a URL.

### 3. The run token

- **It covers chosen items,** 1 to 25 of them, each with one variable name. It never covers "every API token" or a whole Vault, because such a token would silently gain each item added later. ADR-0038 allowed either; this picks the narrower.
- **Only the item's secret is returned,** not its name, address or username. A username isn't secret, so the owner can set it as an ordinary variable.
- **Three kinds of item qualify:** website passwords, API tokens and backup passphrases. Authenticator keys and recovery codes don't. ADR-0031 keeps second factors apart from passwords, and a script holding both would undo that.
- **Variable names** match `[A-Z_][A-Z0-9_]{0,63}` and are different within a token. Capitals only, because Windows treats `Path` and `PATH` as one. Names that start with `KEYNEST_` are refused, and so are names that change how programs load or start: `PATH`, `PATHEXT`, `COMSPEC`, `SHELL`, `IFS`, `ENV`, `BASH_ENV`, `NODE_OPTIONS`, `JAVA_TOOL_OPTIONS`, `JDK_JAVA_OPTIONS`, `_JAVA_OPTIONS`, `PERL5OPT`, `PERL5LIB`, `RUBYOPT`, `RUBYLIB`, and any that starts with `LD_`, `DYLD_` or `PYTHON`.
- **It expires.** The owner chooses 1, 7, 30 (the default) or 90 days. Nothing extends a token.
- **It can't be edited.** A different set of items needs a new token, so a copy that leaked earlier never gains anything. An owner can have 20 at once.
- **Form:** `keynest_run_` and 43 characters that encode 32 random bytes. The prefix lets people and secret scanners recognize one. The database holds only its SHA-256 digest, which is enough for a value this random.

**Storage.** Migration V34 (or the next free number) adds one table, `run_tokens`: token ID, owner (with `ON DELETE CASCADE`), digest, `sealed_details`, `row_version`, created, expiry, last use and number of uses. It also adds `run_token_id` to `security_events` and one more purpose to the CHECK on `passkey_ceremonies`. The name, the variable names and the item IDs are together in `sealed_details`, a Seal v2 envelope under the key `VaultKeys` picks for the owner, with this AAD:

```
"keynest:run-token:v1" || ownerId (16) || tokenId (16) || digest (32) || expiresAt (8, epoch seconds) || rowVersion (8, BE)
```

This does two jobs with no new cryptography. Someone who reads the database doesn't learn that an item is called `STRIPE_LIVE_KEY`, which ADR-0035 already hides elsewhere. And someone who can write to it but lacks the vault keys can't add a token, give one more items, move it to another owner or make it last longer: the envelope no longer opens and the token is refused. §9 says what they can still do.

Creating one is refused while the vault key is the public demo key, or while the keyring is on but not yet writing with data keys, as for saved AI keys. The data key reseal moves these rows too, and a retiring key is kept while a token uses it. With the keyring on, a row that names no data key of its owner is never opened, so turning the keyring on ends the tokens made before. The hourly job deletes such a row, and the reseal deletes one that fails authentication under a data key that did unwrap, because nothing can open it any more. Any other failure keeps the token, refused and listed as unreadable, because an operator may be able to repair the keyring.

### 4. Using a token

`POST /api/v1/run/secrets`, with `Authorization: Bearer keynest_run_…` and an empty body, answers `no-store`:

```json
{"token": {"name": "Website deploy", "expiresAt": "2027-01-30T12:00:00Z"},
 "secrets": [{"name": "DATABASE_PASSWORD", "value": "…"}]}
```

- **A new kind of route.** `RouteAccessCatalog` gains the access level `RUN_TOKEN`, and this is the only route that has it. The central filter and the interceptor behind it accept a run token there and nothing else: no session bearer, no cookie. They never set the request's signed-in owner from it. Every other route that needs or accepts an owner refuses it as an unknown bearer; public routes ignore it, as they ignore any bearer. Tests walk the whole catalog both ways.
- **Never from a web page.** A request with `Origin` or `Sec-Fetch-Site` is refused, whether browser sessions are on or off.
- **Every check runs on every use,** in one transaction: the switch, the token, its expiry, that its owner may still sign in, and for each item what a reveal checks. Nothing is cached, so a revoked token fails at its next use. A run already past the check may finish.
- **All or nothing.** If any item is in Recently deleted, gone, or refused by a check on that item, the answer is `409 RUN_SECRET_UNAVAILABLE` with the variable names affected and no secret at all. A command must not start with half its settings. When the anchor, the keyring or the limits themselves can't answer, it is `503`, and trying later can help.
- **Limits.** The route joins the rate-limited `POST` routes, counted per client address (30 a minute by default). The same limit also counts per token, across all addresses, in the same shared table.
- **An unknown, expired or revoked token,** or one whose details fail authentication or name no data key while the keyring is on, gets the same `401`, so the answer doesn't say which. With the switch off, a request that passes the rate limit and the browser credential checks gets `404`, whatever token it carries.

### 5. Making, seeing and ending tokens

- **Making one** needs a browser session, the account password, and a code or passkey if two-step sign-in is on. A recovery code isn't taken. With **Passkey required** on, a code isn't taken either. The proof is for this one token: nothing stays unlocked. A passkey challenge gets its own purpose, `RUN_TOKEN`. Two-step sign-in isn't required, unlike for saved AI keys, because without it the password alone already opens the whole Vault. This matters because a token outlives the session that made it, so a stolen session alone must not be enough.
- **Guessing.** The route joins the rate-limited `POST` routes. With two-step sign-in on, wrong answers here and in the saved AI key confirmation share one count per owner: the fifth closes both until the owner signs in again with a code or passkey. Since the fixes of #624 the authenticator codes of the other account steps share that count too, and a right passkey on one of those steps also starts it over. Wrong passwords here also share the limit per browser session of all password steps; once it is reached, the answer is `429` with `Retry-After`, before the password is checked.
- **The page lists** each token's name, items and variable names, creation, expiry, last use and number of uses. The token itself is shown once, as plain text and not in a form field, because Chrome and Edge write field contents to disk to restore tabs. **Revoke** needs only the session, because it reduces risk.
- **Everything that signs the owner out elsewhere also ends their tokens,** in the same transaction: changing the password, **Sign out everywhere**, turning two-step sign-in on, and turning **Passkey required** on. The dialogs say how many tokens will end. Turning two-step sign-in off, adding or removing a passkey, and new recovery codes sign nobody out, so tokens stay. An owner who thinks someone got in shouldn't have to remember a second list. The cost is that CI needs new tokens after a password change.
- **Also deleted:** expired tokens, by an hourly job; all of them, by the compromise procedure and by the script a database restore requires (`invalidate-restored-authority.sql`), since a restore could bring back a revoked one (that script is for PostgreSQL, and the guide gives the statement for H2); and one owner's, by the two `remove-second-factor` scripts, which end that owner's sessions.
- **Routes:** `GET` and `POST /api/v1/account/run-tokens`, and `POST /api/v1/account/run-tokens/{id}/revoke`. Listing and revoking work whatever the switch says.
- **Exports** (`.keynest` files) never contain tokens.

**The switch:** `KEYNEST_RUN_TOKENS_ENABLED`, default `false`, read at start. Off, no token works; turned on again, the ones that haven't expired do. It also needs browser sessions, because tokens are made there. ADR-0038 keeps this off by default until the independent security review in M3.

### 6. The record

- Events `RUN_TOKEN_CREATE`, `RUN_TOKEN_REVOKE` and `RUN_TOKEN_USE` carry the outcome, the owner and the token's ID, in a new column `run_token_id`. Never the token, its name, a variable name, an item or a secret.
- Other events are queued and can be dropped under load. These three aren't: the row is written in the transaction that makes, revokes or uses the token, with the token's last use and count. If it can't be saved, no token is made and no secret is returned. The log line is still written, with the same event ID, and a success isn't recorded a second time as an ordinary HTTP event. A refused attempt is an ordinary queued event.
- Tokens that end with a password change, **Sign out everywhere**, two-step sign-in or **Passkey required** each get a `RUN_TOKEN_REVOKE` row in that same transaction. The hourly job, the reseal, the compromise procedure and the scripts write none, and the guide says so.
- **Recent activity** shows creations and revocations. Uses stay out of that list, so a busy CI job can't push a reveal off it. The token's own row shows the last use and the count, and a revoked token's events stay for as long as the operator keeps events (90 days by default).

### 7. The command

`keynest run [options] -- command [arguments]`

| Topic | What it does |
| --- | --- |
| Address | `KEYNEST_URL`. `https` only, except on the same machine (`localhost`, `127.0.0.1`, `::1`). Redirects aren't followed. It waits up to 60 seconds in all, so a sleeping server has time to start, and doesn't try again |
| Token | `KEYNEST_TOKEN`, or a file named by `KEYNEST_TOKEN_FILE` or `--token-file`. With neither, at a terminal, it asks and hides what is typed. There is no `--token` option, because arguments show in process lists and shell history. A token file may end in a line break and may be the UTF-16 that Windows PowerShell's `>` writes. On Linux and macOS a file that other users can read gives a warning, not a refusal, because Docker and Kubernetes mount secrets that way. On Windows its permissions aren't checked |
| Own certificate authority | `KEYNEST_CA_FILE`, a PEM file that is trusted besides the usual authorities, for self-hosters. Certificate checks can't be turned off |
| The server's answer | Checked again before use: at most 25 names, each allowed by the rules in §3, so a wrong server can't set `LD_PRELOAD` |
| The command's environment | Everything it would have had, plus the secrets, minus `KEYNEST_TOKEN` and `KEYNEST_TOKEN_FILE`. A secret replaces a variable with the same name, and one line on the error output names it. On Windows names are compared without regard to case |
| Characters | If a secret or an argument can't be written in the system's encoding, or a secret holds a NUL, the command doesn't start and the message names the variable. Java would otherwise replace the character without a word, for example in a container with no locale set. On Windows, Java 21 itself turns a character of an argument that is outside the system's code page into a question mark, so `keynest.exe` refuses such an argument before it starts Java. The plain JAR can't notice it, and the guide says so |
| When Keynest can't be reached, or refuses | The command doesn't start. Nothing is cached or written to disk |
| Exit code | The command's own. `125` when Keynest fails, `126` when the command can't be started and `127` when it isn't found, as Docker does |
| Ctrl+C at a terminal | The terminal sends it to the command too, also when the output is piped. `keynest` neither passes it on nor stops: it waits and ends with the command's code |
| Stop signals (Linux, macOS) | `SIGTERM` and `SIGHUP` are passed on as `SIGTERM`, and so is `SIGINT` when `keynest` has no controlling terminal (`/dev/tty` can't be opened). This is separate from the output test below, so `| tee`, `CI` and `--masking` don't change it. Then it waits and ends with the command's code. This uses `sun.misc.Signal` from the JDK's `jdk.unsupported` module, because Java's supported interface can't tell signals apart. Killing `keynest` by force leaves the command running |
| Being ended on Windows | Closing the console window ends the command by force. If `keynest.exe` itself is killed, the command and everything it started end too, because whoever killed it expects that, and Java could otherwise still start the command afterwards. When the command ends by itself, what it left running stays. *Build note (January 1, 2027): CI kills `keynest.exe` and checks it; closing the window is untested* |
| Messages | To the error output, naming variables but never values |

**Hiding secrets in the output.** When the output is captured, as in CI logs, Keynest passes it through and replaces each exact secret of 8 characters or more with `[hidden by Keynest]`, also when the command drops the line break at its end. This catches the common accident, a debug line that prints the environment into a stored log. At a terminal the command gets the terminal directly instead, so colors, prompts and progress bars work, and nothing is hidden.

- Java 21 can only tell that input and output are both a terminal. It takes that as "at a terminal", unless the variable `CI` is set. So at a terminal, `2> errors.log` alone isn't noticed, and piped input counts as captured. `--masking` and `--no-masking` decide it by hand.
- It isn't a barrier: an encoded, split or shortened secret passes, and so does one written to a file.
- It changes output that must stay exact if a secret appears in it, such as a database dump.
- If something the command left running keeps the output open, `keynest` ends once it has waited two seconds for more, and something that writes without a pause is cut off after 1 MiB. A slow reader still gets everything the command wrote. On macOS, a command that ends within about a millisecond can still lose what something it started writes later, because Java closes its pipe first; on Linux `keynest` uses a pipe of its own.

1Password's command also hides by default.

**Windows.** `npm`, `yarn` and many others are `.cmd` files there, which Windows runs through `cmd.exe`, and its rules for quoting arguments [can be abused](https://kb.cert.org/vuls/id/123335). Keynest looks the command up through `PATH` and `PATHEXT`. It starts an `.exe` directly. For a `.cmd` or `.bat` it puts every argument in quotes and refuses one that quotes can't make safe (with `"`, `%` or a line break), saying which, instead of guessing. The Windows tests in build step 3 settle the exact list, including arguments that end in a backslash. *Build note (January 1, 2027): CI passes quotes, backslashes, `%` and the other difficult arguments to a program on Windows and compares what arrives. What is refused for a `.cmd` file is covered by unit tests.*

**Language and packaging.** Java 21, in a new module `apps/cli`, with nothing but the JDK's own library. Each release gets one zip each for Windows x64, macOS on Apple silicon, Linux x64 and Linux arm64. Each carries a trimmed Java, so nobody installs Java first. A plain JAR serves everything else, such as Alpine Linux, for those who have Java 21. The Windows zip holds a real `keynest.exe`, never a `.bat`, because a `.bat` would run every argument through `cmd.exe` before Keynest could check it. *Build note (January 1, 2027): `jpackage`, planned here at first, makes a `keynest.exe` that drops empty arguments and quotes and damages a folder name with a space that ends in a backslash. So `keynest.exe` is a small launcher of Keynest's own, about 100 lines of C# built with the compiler that is part of Windows. It starts the Java beside it with every argument unchanged.* Measured on the maintainer's Linux machine with a prototype, not on Windows or macOS: about 0.55 seconds from start to a finished command, a 21 MB compressed runtime and 40 MB unpacked.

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

- **Anyone who steals a token can read its items from anywhere** until it expires or is revoked, without the password or a code. This is the main cost of the feature. The owner limits it by the items they pick, the expiry and by watching the last use.
- **The started command has the secrets,** and so do the programs it starts. Other programs of the same user can read a process's environment, and an administrator can read everyone's. Whatever the command does with them is outside Keynest.
- **The started command can also take the token,** from the `keynest` process or the token file, and read later values with it. Taking the variable away only prevents accidents.
- **A script in the owner's page while they make a token** can read it or change the items they chose, as it can read a password shown there (T02). Without the password it can't make one by itself.
- **Java can't wipe them from memory.** The values stay in the `keynest` process until the command ends.
- **Someone who can write to the database** can already add a session and open the whole Vault with it (T25), so sealing doesn't stop them. It keeps tokens from being an easier or quieter way. With tokens they can bring back a revoked one whose row and value they kept, and reset its creation, last use and count. Only the token's expiry ends that for certain.
- **Whoever runs the server** can read these secrets, as they can the whole Vault (T06).

**Threat model, when built:** a new row for run tokens, which the owner rates with build step 1. T02 and T25 gain what is said above. T06 and T07 name the new sealed value and its plain dates and count. T11's log canary gains a token and its secrets. T16 says that a run token is not an agent grant.

## Tests

- **Where a token works:** every route in the catalog that needs or accepts an owner refuses it except one, public routes ignore it, and that one refuses sessions, cookies, browser pages and two credentials at once.
- **What it returns:** exactly its items; another owner's item can't be put in or read; each refused kind; all or nothing with a deleted, damaged, rolled-back or mismatched item; the new value after a rotation.
- **When it stops:** expiry to the second, revocation, password change, sign out everywhere, two-step turned on, **Passkey required** turned on, the switch off, an account that may no longer sign in, the compromise procedure, both kinds of script, and a revocation racing a use.
- **Tampering:** a changed digest, expiry, owner, ID or version, details from another token, and a row written by hand. All refused.
- **Making one:** without the password, with a wrong or used code, a recovery code, a passkey made for another step, a bearer session, no CSRF value, the fifth wrong answer, too many tokens, items or names, and each refused name.
- **Keyring,** on PostgreSQL and H2: the reseal, a retiring key kept while a token uses it, turning the keyring on later, a damaged row, keyring off, and the demo key refused.
- **Record:** each creation, revocation and use has its event row and count, and none happens when they can't be written. Events and logs at TRACE hold no token, name, variable or secret.
- **The command,** on real Linux, Windows and macOS runners: exit codes, Ctrl+C and stop signals, a command that handles Ctrl+C and carries on, the same with its output piped, arguments outside the Windows code page, a missing command, no locale set, `.cmd` files with difficult arguments, spaces and accents in paths, a secret with line breaks and quotes, a server that is down, slow, redirects, has a wrong certificate or sends a refused name, each kind of token file, each case of the hiding rule, hiding a secret split across two writes, and that no message holds a secret or the token.

## Build order

1. **API:** the migration, tokens, routes, switch, events, reseal, scripts and tests. Security update (M-a to M-d).
2. **Manager Web:** the Run tokens page. New feature (M-a, M-b).
3. **The command:** `apps/cli`, tested on the three systems in CI. New feature (M-a, M-d).
4. **Release files and guides:** the zips, checksums and provenance, a user guide with PowerShell, Bash and GitHub Actions examples, the operator and API pages, and the amended ADRs. Release change (M-f).

Turning the switch off and restarting stops every token. **Before going back a release, stop every instance and run `DELETE FROM run_tokens;`.** The older release doesn't know the table, so a password change or **Sign out everywhere** there wouldn't end a token, and it would work again after the next upgrade. The migration guide says so.

## Choices the owner accepted (D43), as the maintainer suggested them

1. **A token covers only the items you pick, for at most 90 days, and never an authenticator key or recovery codes.** Suggestion: yes.
2. **Whatever signs you out elsewhere also ends your run tokens:** changing your password, signing out everywhere, turning on two-step sign-in or **Passkey required**. Suggestion: yes. It is the safe answer when you think someone got in. The cost is making new tokens for CI afterwards.
3. **The command is written in Java and downloads as a zip from GitHub.** Suggestion: yes. It adds no new language. The cost, in a Linux test, is about 21 MB and half a second per run, and probably a warning from Windows and macOS at first start, because it isn't signed.
4. **Accept the design and build it now, in the four steps above, off by default.** Suggestion: yes. The main cost: anyone who steals a token can read its items from anywhere until it expires or you revoke it. Building now also moves it ahead of the plan, which put it in M3 and after your own AI model (D4, D37).

## References

- [ADR-0020](ADR-0020-agent-trust-boundaries.md), [ADR-0027](ADR-0027-shared-security-state.md) §7, [ADR-0031](ADR-0031-credential-kinds.md), [ADR-0033](ADR-0033-open-security-risks.md), [ADR-0034](ADR-0034-passkeys.md) §5, [ADR-0035](ADR-0035-metadata-sealing.md), [ADR-0038](ADR-0038-ai-plan.md), [ADR-0041](ADR-0041-saved-ai-keys.md) §3, [roadmap](../../contributing/project/roadmap.md) C8 and D4.
- 1Password [`op run`](https://www.1password.dev/cli/reference/commands/run) and Bitwarden [`bws run`](https://bitwarden.com/help/secrets-manager-cli), as read on December 31, 2026. Neither was tested.
- CERT/CC [VU#123335](https://kb.cert.org/vuls/id/123335) on passing arguments to Windows batch files, and OpenJDK's draft [Safer Process Launch](https://openjdk.org/jeps/8263697).
