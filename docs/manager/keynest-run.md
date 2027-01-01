# Give a script its secrets with `keynest run`

`keynest run` starts a command with a few secrets from your Vault in its environment. The script or CI job no longer needs a copy of them, and after you rotate a password in Keynest the next run gets the new one.

It works with a **run token**, which you make in Manager Web. A token reads only the items you choose, for at most 90 days. It can't change, list or export anything.

> **Don't give a run token to an AI agent unless it may see the secrets.** Whoever has the token, and every program you start with it, can read them. Keynest can't stop a program from printing its environment.

Your server's operator has to turn run tokens on ([operator guide](../operators/run-tokens.md)).

## Make a token

1. In Manager Web, open **Account settings → Run tokens** and choose **New token**.
2. Name it after what will use it, such as `Website deploy`.
3. Search for each item it may read and choose **Add**. Website passwords, API tokens and backup passphrases qualify; authenticator keys and recovery codes don't. Check the variable name Keynest suggests for each one, such as `DATABASE_PASSWORD`. That is the name your command reads.
4. Choose when it expires, then **Continue**. Confirm with your password and, with two-step sign-in on, a code or a passkey.
5. Copy the token and store it. Keynest shows it only once.

The command gets only each item's secret, not its username or address. Set those as ordinary variables.

## Get the command

Download the file for your system from the [Keynest release](https://github.com/JordyNicholas/Keynest/releases) on GitHub. Nothing else needs to be installed for the first four:

| System | File |
| --- | --- |
| Windows, x64 | `keynest-<version>-windows-x64.zip` |
| macOS, Apple silicon | `keynest-<version>-macos-arm64.zip` |
| Linux, x64 | `keynest-<version>-linux-x64.zip` |
| Linux, arm64 | `keynest-<version>-linux-arm64.zip` |
| Anything else with Java 21, such as Alpine Linux | `keynest-<version>.jar`, started with `java -jar keynest-<version>.jar` |

Releases made before this command don't have these files. Check the download against its line in the release's `SHA256SUMS.txt`, or [check where it was built](../security/release-verification.md). Then unzip it and keep the folder together, because `keynest` uses the files beside it. Either call it by its full path or add the folder to your `PATH`.

**The files aren't signed for Windows or macOS,** so your system may warn you or refuse the first start. Check the download first. Windows then offers **More info → Run anyway**. On macOS you can remove the mark that the browser put on it:

```bash
xattr -dr com.apple.quarantine keynest-<version>-macos-arm64
```

## Use it

`keynest` reads two settings, and the command goes after `--`:

- `KEYNEST_URL`, the address where you open Manager Web, or your API's own address. It must start with `https://`, except on the same machine.
- `KEYNEST_TOKEN`, the token, or `KEYNEST_TOKEN_FILE`, a file that holds it. Without either, `keynest` asks for the token at a terminal and hides what you paste.

### PowerShell

```powershell
$env:KEYNEST_URL = "https://keynest.example.com"
keynest run -- npm run deploy
```

To keep the token in a file, so you aren't asked each time:

```powershell
Read-Host "Run token" | Set-Content "$HOME\keynest-deploy.token"
$env:KEYNEST_TOKEN_FILE = "$HOME\keynest-deploy.token"
```

### Bash

```bash
export KEYNEST_URL=https://keynest.example.com
keynest run -- ./deploy.sh
```

And with a file that only you can read. Like the PowerShell line above, this shows the token on your screen while you paste it:

```bash
(umask 077 && cat > ~/.keynest-deploy.token)   # paste the token, press Enter, then Ctrl+D
export KEYNEST_TOKEN_FILE=~/.keynest-deploy.token
```

**Give a secret the variable name that its program reads,** instead of passing it as an argument. PostgreSQL's `psql` reads `PGPASSWORD`, for example, so give the item that name when you make the token:

```bash
keynest run -- psql -h db.example.com -U app app
```

An argument such as `--password=$DATABASE_PASSWORD` wouldn't work here, because your shell fills it in before `keynest` starts. It would also show the secret to other users of the machine, who can see the arguments of running programs.

### GitHub Actions

Save the token as a repository secret named `KEYNEST_TOKEN`. Replace the version with the release you checked, and `<sha256>` with the 64 characters at the start of that file's line in `SHA256SUMS.txt`:

```yaml
jobs:
  deploy:
    runs-on: ubuntu-24.04
    steps:
      - uses: actions/checkout@v4
      - name: Get keynest
        env:
          VERSION: <version>
          SHA256: <sha256>
        run: |
          cd "$RUNNER_TEMP"
          file="keynest-$VERSION-linux-x64.zip"
          curl -fsSLO "https://github.com/JordyNicholas/Keynest/releases/download/v$VERSION/$file"
          echo "$SHA256  $file" | sha256sum -c -
          unzip -q "$file"
          echo "$RUNNER_TEMP/keynest-$VERSION-linux-x64" >> "$GITHUB_PATH"
      - name: Deploy
        env:
          KEYNEST_URL: https://keynest.example.com
          KEYNEST_TOKEN: ${{ secrets.KEYNEST_TOKEN }}
        run: keynest run -- ./deploy.sh
```

GitHub doesn't know the secrets that Keynest hands over, so its own log masking doesn't cover them. `keynest` hides them itself, as described next. Don't use the token in a job that runs code from a pull request you haven't read.

## What it does

- **Hides secrets in captured output.** In CI (when the variable `CI` is set), or when its input or output isn't the terminal, as with a file or another program, each secret of 8 characters or more shows as `[hidden by Keynest]`. At a terminal the command writes directly to it, and nothing is hidden. If only the error output goes to a file, as with `2> errors.log`, `keynest` doesn't notice, so add `--masking`. `--masking` and `--no-masking` decide it yourself. Hiding catches accidents, not intent: a secret that the command encodes, splits or writes to a file passes.
- **Use `--no-masking` when the output must stay exact,** such as a database dump that you redirect to a file.
- **Ends with the command's own exit code.** `125` means that `keynest` itself failed, `126` that the command couldn't be started and `127` that it wasn't found.
- **On Windows, ends the command with itself.** If something ends `keynest.exe` by force, the command and everything it started end too.
- **Starts nothing if anything is wrong.** If Keynest can't be reached, refuses the token, or one of the items is gone, your command doesn't start. It doesn't try again by itself.
- **Keeps nothing.** Secrets and answers aren't written to disk.
- **Takes the token away from the command.** `KEYNEST_TOKEN` and `KEYNEST_TOKEN_FILE` aren't passed on. This prevents accidents; a program you start can still find the token if it looks for it.
- **Passes on only the input, the output and the error output.** Other files that your shell opened for the command, as with `3<file`, don't reach it.

`keynest --help` lists the options.

## When it doesn't work

| Message | What to do |
| --- | --- |
| `Keynest doesn't accept this run token` | It expired, was revoked, or ended when you changed your password. Look in **Run tokens** and make a new one |
| `these variables can't be filled` | An item was deleted or can't be opened. Restore it from **Recently deleted**, or make a new token without it |
| `run tokens are turned off on this Keynest server` | Ask the operator |
| `this address has no Keynest with run tokens` or `the answer isn't Keynest's` | Check `KEYNEST_URL` |
| `can't trust the certificate` | If your Keynest uses your own certificate authority, set `KEYNEST_CA_FILE` to its PEM file. The check can't be turned off |
| `this token or address was used too often` | Wait as long as the message says. By default a token can be used 30 times a minute |
| `has a character this system's language setting can't pass on` | On Linux, often in a container, set `LC_ALL=C.UTF-8` |
| `can't be passed safely to a .cmd or .bat file` | On Windows, `npm` and many others are `.cmd` files, whose arguments can't hold a quote, a `%` or a line break. Put that value in a variable or a script instead |

On Windows an argument with a character outside your system's language, such as Japanese text on an English system, can't be passed on. `keynest` says so and starts nothing. Secrets aren't affected. The same goes for the folder that holds `keynest`: put it where the folder names use your system's own letters, or it won't start.

The plain JAR on Windows has two more limits, which the Windows zip doesn't have. `java` replaces an argument with `*` or `?` in it by matching file names, and it turns such a character into a question mark without saying so.

## End a token

Open **Account settings → Run tokens** and choose **Revoke**. It stops at its next use; a command that already started keeps the secrets it has. If a token may have leaked, revoke it, then also change the secrets it covered.

Every run token ends when you change your password, sign out all devices, turn on two-step sign-in or turn on **Passkey required**. Your jobs need new ones after that. The list shows when each token was last used and how often, which helps you notice a use that wasn't yours.
