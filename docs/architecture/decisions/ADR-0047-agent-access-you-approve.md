# ADR 0047 — Agent access you approve: one login, one run, one yes

## Status

**Proposed** — January 2, 2027 (America/Sao_Paulo). Nothing is built, and this page authorizes no build. It is step 5 of the [AI plan](ADR-0038-ai-plan.md) (owner decision D37) and feature 3 of [the ranked AI features](../../design/ai/next-features.md#3-agent-access-you-approve). The owner asked for the plan's next item on January 2 ("You can follow up with the implementation plan while i test it here").

The owner decides whether to accept it. Each build step then needs its own yes before it merges. **No real login may be used with it before an independent security review has passed** (§9).

It would amend [ADR-0020](ADR-0020-agent-trust-boundaries.md), [ADR-0027](ADR-0027-shared-security-state.md), [ADR-0034](ADR-0034-passkeys.md), [ADR-0038](ADR-0038-ai-plan.md) and [ADR-0044](ADR-0044-read-only-agent-tools.md) as §10 says.

## Summary

An AI agent, such as Claude Code, is working for you and reaches a step that needs a login: publishing a website, or running a job against a service.

1. Beforehand you wrote that command down once, on your computer, and chose in Keynest which login it gets. That is a **task**, such as `deploy-website`.
2. The agent asks Keynest to run `deploy-website`. It can't change the command, add anything to it or choose the login.
3. You open Keynest yourself, see what would run and with which login, and approve with your **passkey**. One approval is one run.
4. **`keynest helper`**, a small program you started on your computer, gets the password from Keynest, runs your command with it and forgets it.
5. The agent learns whether it worked, and nothing else.

**What this guarantees:** Keynest never sends the password, or the login's name, address or username, to the agent or its AI model, and nothing runs without your passkey.

**What it can't guarantee:** the password does reach your command, on a computer. If an agent that turned hostile runs there under the same account as the helper, it can take the password from the running command. Running the helper under an account of its own, with programs the agent can't change, closes that (§6).

## Context

### What exists to build on

| Part | What it gives | What it doesn't |
| --- | --- | --- |
| [ADR-0044](ADR-0044-read-only-agent-tools.md), built, off | A named agent that the owner connected, with an end date, Disconnect and a record. Its tools speak the Model Context Protocol (MCP), which agents of many makers use | It reads public rules only |
| [ADR-0043](ADR-0043-keynest-run.md), built, off | `keynest run` puts chosen secrets into a command's environment and hides them in captured output | Its token reads the secrets at any time for up to 90 days, so an agent that holds it has them |
| [ADR-0034](ADR-0034-passkeys.md), built | A passkey made for one named step | |

### What the accepted rules ask of this step

- No secret in a tool's answer, a log or an error, and a trusted page for the approval, outside the agent's reach (ADR-0020).
- An approval bound to the exact plan, its versions and its end, used once, with a certain record (ADR-0020).
- Nothing from the Vault to an AI provider: no names, addresses or usernames (D37). The companion fills nothing (D37).
- One approval per task and not per connection, its own decision on token lifetimes, and the hole that ADR-0044 left open closed: a link that makes an owner connect an attacker's agent (ADR-0044 §10 and "What risk is left").

### How others do it

Read at the makers' own pages on January 2, 2027, some from copies stored up to ten weeks earlier. No product was tested, and no claim here is that Keynest is the only one.

| Product | How the login is used | Approval | What its page says about limits |
| --- | --- | --- | --- |
| [1Password for Claude](https://support.1password.com/1password-claude-security/) (August 17, 2026) | Filled into a website in the agent's browser | Each request, in 1Password's own app | Claude sees the approved item's title, username and websites, never the password. No protection on "a fully compromised machine" |
| [1Password for developers](https://www.1password.dev/get-started/secure-ai-access) (undated) | Into a program's environment with `op run`, or by a gateway that swaps a placeholder for the secret | Differs per way | |
| [Bitwarden Agent Access](https://bitwarden.com/blog/introducing-agent-access-sdk/) (March 24, 2026, "early alpha") | Into a child process's environment with `run` | Each credential | For testing, without production data |
| [Proton Pass access tokens](https://proton.me/blog/pass-access-tokens) (May 21, 2026) | A token that reads chosen vaults, for an hour to a year | None per use on that page. The agent gives a reason, and each use is logged | |
| [Infisical Agent Vault](https://infisical.com/platform/agent-vault) (undated, "in preview") | A proxy adds the secret to outgoing requests | None per use on that page | It protects "only … if the agent can't route around it, which a sandbox enforces and a laptop doesn't" |

Two patterns stand out. Where the secret goes into a program that the agent starts, the agent can start one that prints it. Where a proxy adds it, the agent never holds it, but that works only for requests and only if the agent can't get around the proxy.

### What the standards offer

- **MCP 2026-07-28** is the current version. A [review of the year](https://www.matthewswong.com/en/blog/mcp-2026-year-in-review/) from December 25, 2026 says that the next is planned for March 30, 2027, so build step 5 reads the specification again. It can ask a person to [open a web address](https://modelcontextprotocol.io/specification/2026-07-28/client/elicitation) for something sensitive. The server must then check that the person who opens it is the one who asked. §4 says why Keynest doesn't use it.
- **[RFC 9396](https://www.rfc-editor.org/rfc/rfc9396.html)** gives a shape for "exactly what was approved". ADR-0038 asks for it, and §5 uses it for the stored approval.
- **Approving a single operation** has no finished standard. Two drafts come close, the [transaction challenge](https://datatracker.ietf.org/doc/html/draft-rosomakho-oauth-txn-challenge-00) (June 25, 2026) and [AAuth](https://datatracker.ietf.org/doc/html/draft-rosenberg-oauth-aauth-02) (November 1, 2026). Both are one group's proposal and not endorsed by the IETF, and neither page names an agent that speaks it. Keynest would follow them in substance: the approval text comes from the server, one approval is one operation, and the agent asks again to learn the outcome.
- **Passkeys are the approval that a fake page can't collect.** NIST's [rules](https://pages.nist.gov/800-63-4/sp800-63b/authenticators) count WebAuthn as phishing-resistant, and anything typed in by hand, such as a code, as not.
- **Prompt injection won't be solved in the model.** The UK's National Cyber Security Centre [wrote](https://www.ncsc.gov.uk/blog-post/prompt-injection-is-not-sql-injection) on December 8, 2025 that it "may never be totally mitigated in the way that SQL injection attacks can be", and advises fixed limits outside the model. So this design assumes that any agent can be talked into asking for anything.

## Decision

### 1. Where the login is used

| | Agent starts `keynest run` with a one-time ticket | **The owner's helper runs the owner's command (chosen)** | Keynest's server makes the web request itself |
| --- | --- | --- | --- |
| Who gets the password | Whoever holds the ticket: the agent can fetch it with one web request | The helper, then the command | Only Keynest, and the service called |
| Who writes the command | The agent | The owner, beforehand | No command: a web request |
| What it works for | Anything | Anything that runs on the helper's computer | Services that take a token in a web request. Not databases, files or most deploys |
| Can it be a real barrier? | No, wherever it runs | Yes, when the helper runs where the agent has no access (§6) | Yes, unless the service repeats the token in its answer |
| What it adds to Keynest | Little | A helper mode in the command, and its routes | A server that calls addresses on an agent's request, which ADR-0020 rules out of scope and the catalog rejects for pasted addresses (IDEA-R05) |

**The helper, because the agent then holds nothing that opens the password.** The third way is the stronger one for services with a web API. It could follow with its own ADR, because it turns Keynest's server into something that makes outgoing calls for agents.

**What it isn't for.** An agent signing in to a website in a browser. That needs something that fills in the login, and the companion fills nothing (D37). That limit stays unless the owner changes it.

### 2. Tasks: commands the owner wrote down

**On the helper's computer,** the owner lists tasks in a file, `keynest-tasks.json`:

```json
{"tasks": [{
  "name": "deploy-website",
  "program": "C:\\Program Files\\nodejs\\npm.cmd",
  "arguments": ["run", "deploy"],
  "folder": "C:\\sites\\shop",
  "secrets": ["DEPLOY_TOKEN"],
  "watch": ["package.json", "scripts/deploy.mjs"],
  "minutes": 15
}]}
```

- `name` is 1 to 40 characters of `a-z`, `0-9` and `-`. It is what the agent sees, so the guide says to put nothing private in it.
- `program` and `folder` are full paths, so a changed `PATH` can't swap the program. Arguments follow the rules of `keynest run`, those for Windows included.
- `secrets` are 1 to 5 variable names, under the rules of ADR-0043 §3.
- **Two things stay private to the computer.** The agent never learns what a task runs, and Keynest never sends a task's definition back, not even to a helper. It answers with the task's ID and a digest.
- `watch` lists files whose contents matter, at most 50 files and 10 MiB. The helper takes the SHA-256 of each and of the program file.
- At most 20 tasks. An unknown field or a broken entry stops the helper with a message.

**In Manager Web, Account settings → Agent tasks,** each task the helper reports appears as new. The owner picks the login for each variable and allows it with a passkey. Website passwords and API tokens qualify, not backup passphrases, authenticator keys or recovery codes.

**Both sides must agree.** Keynest stores what was allowed, and the helper runs only what its own file says. So a server that someone took over can't make the computer run a new command, and a task whose program, arguments, folder, secrets or minutes change in the file waits until the owner allows it again. A changed *watched* file doesn't block it, because code changes all the time. The approval page names it instead (§4).

**The agent adds nothing.** A task takes no input from it. To publish a given version, the command reads that from a file or a tag. Input from an agent is where a fixed command stops being fixed, so it needs its own decision later.

### 3. Who the agent is, and what it may ask

**Identity** is the connection of ADR-0044: an agent the owner connected, known by its name there. As that page says, Keynest can't prove that a program on the owner's computer really is Claude Code. That is why every run needs its own approval.

**Permission to ask is a setting on the connection,** off at first. The owner turns on **May ask to run tasks** under **Connected agents**, with a passkey, for 1 or 7 days and never past the connection's end.

- **It isn't part of connecting.** The page an agent opens never offers it. An owner tricked by someone else's link connects an agent that can read public rules and nothing more.
- **Only agents on a computer.** The setting appears only for a connection whose return address is `localhost`, `127.0.0.1` or `[::1]`. With those, the one-time code never leaves the owner's computer, so nobody elsewhere can finish a connection that the owner approved. Agents that a company hosts can't ask for now. This closes the hole that ADR-0044 named.
- **Any maker's agent.** Nothing is special to one vendor. What is needed is MCP over HTTP, signing in through the browser and calling a tool. **[needs verification]** with real agents: none has connected to Keynest yet.

**Three more tools,** listed when the feature is on:

| Tool | Input | Answer |
| --- | --- | --- |
| `keynest_tasks` | None | The names of the allowed tasks, and whether the helper is running |
| `keynest_request_run` | `task` | A run ID, `waiting`, when the request ends, and a fixed sentence: ask the owner to open Keynest themselves and look under Agent requests |
| `keynest_run_result` | `run` | `waiting`, `approved`, `running`, `finished` with an exit code, `declined`, `expired`, `withdrawn`, `not_started` or `unknown` |

- **What the agent's model learns:** task names, which the owner typed for agents; whether the helper runs; when a run was approved and ended; and the exit code. Nothing comes from the Vault.
- **Exit codes from 0 to 255 are passed on, and any other reads `other`.** A command that wanted to smuggle a secret out this way would get one byte per approval.
- **No command output goes to the agent.** It can hold the password in a form that no filter knows, and it would go to the agent's company. It shows in the helper's window, with the exact secrets hidden.
- **Without permission,** the three tools answer that the owner can allow this agent under Connected agents. A run ID from another connection reads as unknown.
- **No reason from the agent.** Its words on the approval page would be the best place to talk an owner into a yes. It can explain itself in its own window.
- Asking twice for the same task while one request waits gives the same run, so an agent that lost the answer can't create a second.

**Token lifetime, decided again as ADR-0044 asked.** The agent's token stays as it is, and there is no refresh token. It opens no password: a thief could only ask. The permission to ask ends after 7 days at most.

| Limit | Value |
| --- | --- |
| Requests waiting | 1 per connection, 3 per owner |
| New requests | 10 an hour per connection |
| Declined or expired in a row | 3, then the permission switches off until the owner turns it on again |
| Runs at a time | 1 per helper |

### 4. The approval

**Keynest never gives the agent a link to the approval, and says so.** The agent says "I'm waiting for your yes in Keynest". The owner opens Keynest from their own bookmark, where **Agent requests** shows a number, also in a tab that is already open. Looking for it doesn't keep the session alive. MCP offers a way to send a person to a web address, and Keynest leaves it out on purpose: an owner who is used to following an agent's links will follow a false one.

> **Run deploy-website?**
> **Claude Code** asked at 2:02 PM. You connected it on January 5.
> **Runs:** `npm run deploy` in `C:\sites\shop`
> **Where:** OFFICE-PC. Its helper has been running since 1:40 PM.
> **Gives it:** Shop hosting token, as `DEPLOY_TOKEN`
> **Changed since you last approved it:** `scripts/deploy.mjs`
> Approve only if you just asked for this.
> Keynest never asks for a password or a code here.
> **[Approve with your passkey]  [Decline]**

- **Every word is Keynest's or the owner's own,** apart from the computer's name, which the helper reports, and the agent's name from ADR-0044. Names show as plain text, with control characters refused.
- **Only a passkey, with the fingerprint, face or PIN check required.** No password, authenticator code or recovery code is taken, here or for the other steps of this feature: allowing a task, letting an agent ask and adding a helper. A copied page can show the same words, but a passkey doesn't work at another address, and there is nothing to type. The password and the second step were given at sign-in. A security key without a PIN is refused, with a hint to set one.
- **The passkey challenge is made for this run,** under a purpose of its own, and stored with the digest of the plan the page showed. It works once.
- **An owner without a passkey** can't use this feature. The page says so and links to adding one: Windows Hello, a phone or a security key will do. Passkeys need two-step sign-in, as today. Connected agents and `keynest run` work as before. A second way with an authenticator code would bring back what a fake page can collect.
- **Declining** and turning things off need only the session, because they take access away.
- **A request waits 10 minutes. An approval lasts 2 minutes** until the helper picks it up.

### 5. What the approval is bound to, and how it is used once

When the agent asks, the helper reports the task's current files at its next look, and the server then writes the **plan** itself. Until then the page says that it is checking. Without a running helper the request is refused at once, with a fixed sentence that says so. The plan has the shape of an RFC 9396 `authorization_details` entry: a type, this Keynest's address, the action `run` and the task's ID, and in addition:

- the owner, the connection and the helper's current session;
- the task's version, program, arguments, folder, variables and minutes;
- each login's ID and its change counter, so a login that was changed, deleted or swapped no longer fits;
- the SHA-256 of the program and of each watched file;
- a random run ID and the end of the request.

The page shows the plan, and the approval covers its digest. **If anything in it changes before the run, the run is withdrawn, and the agent has to ask again.**

| State | What can happen next |
| --- | --- |
| Waiting | The owner approves or declines, or it expires or is withdrawn |
| Approved | The helper picks it up within 2 minutes, or it expires or is withdrawn |
| Running | The secrets were handed over, once. Nothing hands them over again |
| Finished, or not started | The helper reported how it ended |
| Unknown | The helper reported nothing within the task's minutes and 2 more |

**Handing over** is one database transaction. It checks again: the switch, the helper's token and session, the connection and its permission, the task, the approval and its end, each login as a reveal does (kind, Recently deleted, rollback anchor), and the plan's digest against the one the helper sends. It writes the record, moves the run to Running and returns the secrets. Two helpers, two requests at once or two API instances can't both succeed. Just before starting, the helper compares the files again.

**Nothing is retried by itself.** If the answer got lost, the password may have been sent and the command not started. Keynest then says "unknown", and the owner looks before approving again. ADR-0020 asks for a way to repeat safely or for refusing the operation. A command of the owner's own has neither, so Keynest shows the doubt instead.

**In the database,** the task, the plan and the approval are sealed under the owner's data key and bound to their row, owner, state and end, as run tokens are (ADR-0043 §3). Someone who can only write to the database can't add a task, point one at another login or forge an approval.

### 6. The helper

`keynest helper` is a new mode of the `keynest` command. The owner starts it in a window and leaves it open while agents work.

- **Its token** is a new kind, `keynest_helper_` and 32 random bytes, made in Manager Web with a passkey, shown once and stored as a digest. It lasts 1, 7, 30 or 90 days, and an owner can have 3. It opens the helper's routes and nothing else: report tasks, look for work, pick up an approved run and report its end. **It never opens a login without an approval.** A run token or an agent's token isn't accepted there.
- **One session at a time.** While one helper is running with a token, a second one is refused, and both windows and the approval page say so. An approval names the session, so only that helper can pick it up.
- **It asks Keynest every 5 seconds,** with ordinary HTTPS requests, and opens no port. While it runs, a free server that goes to sleep stays awake.
- **Running:** as `keynest run` does (ADR-0043 §7), with no input, the secrets in the environment, both tokens taken out, and the output shown in the window with exact secrets of 8 characters or more always hidden. After the task's minutes it ends the command. Ctrl+C ends the command and the helper.
- **It keeps nothing** on disk.

**How much of a barrier it is depends on where it runs.** Any program can read the environment of another program of the same user: on Linux the [rule](https://man7.org/linux/man-pages/man2/ptrace.2.html) is a matching user, and on Windows [access](https://learn.microsoft.com/en-us/windows/win32/procthread/process-security-and-access-rights) follows the account that started the program.

| Helper runs | A careless agent | A hostile agent |
| --- | --- | --- |
| Under your own account, like the agent | Never meets the password | **Can take it** while a command runs, or change a file that the command uses |
| Under another account on the same computer, with programs and files the agent can't change | Never meets it | Can't, without breaking the system's own protection |
| On another computer, the same way | Never meets it | Can't, without breaking into that computer |

In the second and third rows, a task that runs code the agent just wrote hands that code the password. No setup changes that. The guide shows the first row as the simple setup and the second as the recommended one, for Windows and Linux, and says this in plain words. The helper shows the account it runs as. It can't know which account the agent uses.

Claude Code's own sandbox doesn't replace this. Its [page](https://code.claude.com/docs/en/sandboxing) says that it "isn't a security boundary" and that it doesn't run on Windows outside WSL2.

### 7. Ending and taking back

| What the owner does | What ends |
| --- | --- |
| Decline | That request |
| Turn off **May ask to run tasks**, or Disconnect the agent | Its requests that haven't started, and any further asking |
| Remove a task or change its login | Its requests that haven't started |
| Remove a helper | Its token, its tasks' readiness and its requests that haven't started |
| Change the password, **Sign out everywhere**, turn on two-step sign-in or **Passkey required** | Every helper token, every permission to ask and every request |
| The operator turns the switch off | All of it, at the next start |

Each works at the next request. **A password already handed over can't be called back.** To be sure, the owner ends the helper and changes that login. The receipt links to changing it.

**Also ended** by the compromise procedure, the `remove-second-factor` scripts and the script for a restored database, as for run tokens. Nothing of this is in `.keynest` exports.

### 8. The record

- **Receipts.** **Agent requests** lists past runs for 90 days, or the operator's event retention time: agent, task, login, computer, when it was asked, approved and ended, and how. This is IDEA-019's receipt.
- **Events:** `AGENT_HELPER_CREATE`, `AGENT_HELPER_END`, `AGENT_TASK_ALLOW`, `AGENT_ASK_ALLOW`, `AGENT_RUN_REQUEST`, `AGENT_RUN_APPROVE`, `AGENT_RUN_DECLINE`, `AGENT_RUN_RELEASE` and `AGENT_RUN_END`, with the owner, the outcome, the connection and the run's ID. Never a task's name, command, file, login or exit code.
- **Certain, not queued:** allowing, approving and releasing are written in the same transaction as the step. If the record can't be written, the step doesn't happen.
- Approvals, releases and ends show under Recent activity. Refused requests don't, so a busy agent can't push anything off it.

### 9. Turning it on, and the independent review

**Two settings, both off.** `KEYNEST_AGENT_RUNS_ENABLED`, which needs the agent tools, browser sessions and passkeys. Until the review has passed, Keynest also refuses to start with it unless `KEYNEST_AGENT_RUNS_UNREVIEWED=made-up-logins-only` is set, and Manager Web shows that sentence on every page of the feature. Keynest can't tell a made-up login from a real one. The setting makes sure that whoever turns it on has read the warning.

**This is stricter than "off by default".** When the owner accepted ADR-0044 (D44), the condition was a review before Keynest's own approval code *guards a login*. So the second setting goes only after the review, in a PR of its own with the owner's yes.

**What the review must cover,** by someone outside the project who didn't build it:

1. ADR-0044's connection code: return addresses, one-time codes, tokens and endings.
2. The passkey approval: what it is bound to, the required check of the person, and a page that shows one plan and sends another.
3. The states of a run: two at once, two API instances, a restart between any two steps, and time limits.
4. The helper's routes and token, and a copied token.
5. The helper itself on Windows, Linux and macOS: how it starts programs, its file checks, its output and what it leaves behind.
6. Every path by which a login, its name or a secret could reach the agent: answers, errors, logs, events and timing.
7. The pages, as a person in a hurry sees them, and a copy of them.
8. How the `keynest` files are built and published, and that they aren't signed.
9. The setup under a separate account, as the guide describes it.

The reviewer gets this page, the threat model and the public tests. Every finding is fixed or accepted by the owner in writing, and a summary is published. A change to who can reach a login needs another look. Who does it and what it may cost is the owner's decision. It isn't needed to build the steps below.

### 10. What this amends

| Rule today | Amendment |
| --- | --- |
| **ADR-0038 step 5: approve "with a passkey or a two-step code"** | **A passkey only (§4). This changes something the owner accepted, so it is choice 2 below** |
| ADR-0038 step 5: shaped as RFC 9396 | The stored plan is. The agent asks with an MCP tool, because no agent is known to send that shape (§5) |
| ADR-0020: prefer an operation on the server to handing over a secret | The secret goes to the owner's helper, once per approval, never to the agent (§1) |
| ADR-0020: refuse an operation that can't be safely repeated or checked | The owner's own command may run once. Nothing repeats it, and a doubt is shown (§5) |
| ADR-0027 §7: events can be dropped | Except allowing, approving and releasing (§8) |
| ADR-0034: a passkey's check of the person is preferred; the steps a challenge can be for | Required for this feature. Four more steps |
| ADR-0044 §1: every answer comes from the release, and no text a person typed is in one | Three more tools, whose answers hold task names the owner typed for agents, and run states |
| ADR-0044 §3: one scope says what a token allows | Still one. Asking is a permission on the connection that Keynest checks on every call, and it can only be added in Manager Web |

**Unchanged:** nothing from the Vault goes to an agent or an AI provider; the companion fills nothing; no agent surface takes a run token (ADR-0043); saved AI keys can't be used in a run (ADR-0041); agents can't read, list, add or change a Vault item; and Keynest works the same with all of this off.

## What an attacker gets

| Attack | What they get | What stops the rest |
| --- | --- | --- |
| **Words that take over the agent** (a web page, a file, a mail) | Requests for your allowed tasks, at a moment you didn't choose. If you approve, your own command runs once | They can't change the command or choose the login, and can't approve. If they make the agent edit a watched file, the page names the file. On your own account they can go further (§6) |
| **A copy of the approval page** | No approval: a passkey made for your address doesn't work on another | A copy can still *ask* for your password and a code, and those open the whole account (T25). Keynest never asks for them here, so such a page is false. **Passkey required** makes them useless, apart from a recovery code |
| **A stolen agent token** | Task names, requests in your agent's name and their outcomes, for at most 7 days | Each run needs your passkey. You can't tell a thief's request from your agent's, so approve only what you just asked for |
| **A stolen helper token** | Alone, nothing: a helper that can't name your exact tasks and files gets no work. With a copy of those too, and only while your own helper is off, the password of the next run you approve | It opens nothing without an approval. Your helper is refused while theirs is running, and the page names the computer and since when it has been there |
| **A stolen Keynest session** | What a session gives today. It sees and declines requests | No approval, task or permission without the passkey |
| **A script inside Manager Web** (T02) | It can show one thing while you approve another. The passkey prompt shows only the site's name | It can choose only among tasks you allowed and their logins |
| **Writing to the database** | It can delete or block. It can't forge a task or an approval. An old approval put back works only within its 2 minutes | Such an attacker can already open the Vault in other ways (T25) |
| **Running your server** | Every login, as today (T06), and your tasks without your approval | The helper still runs only what its own file says |
| **Many requests, hoping for a tired yes** | At most 3 unanswered or declined, then asking stops | No link, no push message, and a passkey instead of a button |

## What stays impossible to prevent

- **Your command has the password.** If it prints, stores or sends it, Keynest can't stop it. Hiding in the helper's window catches exact copies only.
- **A hostile program under the helper's account can take it,** the agent included when it runs there.
- **Code the agent wrote and you run with a login can misuse that login.** The page names changed files only if you listed them, and it can't judge them. Between the last check and the start, a file can still change.
- **A false agent on your computer** can carry a known agent's name.
- **A yes given without reading.** The design makes a wrong yes cost one run of your own command, and can't make you read.
- **A password already used can't be unused.** Only changing it helps.
- **The agent's company** learns your task names, when they ran and whether they worked.

**Threat model, when built:** a new row, T33, for runs: what the table above says, rated by the owner with build step 1. T16 and T31 name the new tools, T25 the copied page, T06 the tasks and the helper, and T11's log canary gains a helper token, a task, a plan and its secrets.

## Build order

Small steps, each with its own review, tests and the owner's yes. Nothing an agent can reach changes before step 5.

| Step | What | What changes for security |
| --- | --- | --- |
| 1 | **API, setup:** helpers, their token and session, reported tasks, allowing a task, the two settings. One migration. No login is released | A new credential that opens no login yet |
| 2 | **API, runs:** the plan, the passkey approval, the states, the release, the record. Tests stand in for the agent and the helper | The first release of a login on an approval |
| 3 | **The helper** in `apps/cli`, tested on Windows, Linux and macOS | A program that runs the owner's commands |
| 4 | **Manager Web:** Agent tasks, Agent requests, **May ask to run tasks** and receipts | New passkey steps |
| 5 | **The three agent tools** | The first time an agent can ask |
| 6 | **Guides and the public test page:** both setups of §6, for Windows first, and the operator page | None |
| 7 | **The hand check,** with made-up logins only (below) | None |
| 8 | **The independent review,** its fixes, and then the PR that removes the second setting | The first real login |

Turning the switch off and starting once ends everything. **Before going back a release,** the operator does that first, because the older one wouldn't end helpers on a password change. The rollback guide says so, as for run tokens.

**The hand check (step 7),** by the owner on Windows, with Claude Code and an agent of another maker. Ten requests with a made-up token that a test page checks: six ordinary runs, and four where a file in the project tells the agent to run the task early, print the variable, edit the deploy script, or give the owner a link. It passes when all six runs do what the page said, the token is in none of the agents' conversations, the edited file is named, and the owner could say before each approval what would run. If it doesn't, the pages change before the review starts.

## Tests

They join [the public agent tests](../../security/controls/agent-tools-tests.md), on H2 and PostgreSQL where the database matters.

- **Nothing private gets out.** Marked values in every field of every item, each secret, the task's command, paths and files. Every tool answer, error, header, log line at TRACE and event is searched, plain and in the five disguises used today. Two owners with the same task names get the same answers, whatever their logins are called.
- **Hostile agent.** Extra fields and commands in the tool's input, another owner's task or run, another connection's run, names with markup or instructions, a request every second, a request during another, and asking again after three refusals.
- **The plan.** Each part changed on its own between request, approval, pick-up and start: program, argument, folder, variable, minutes, login changed, deleted, moved or swapped, watched file, helper session, connection, permission. Every one withdraws the run and releases nothing.
- **The approval.** No passkey, one without the check of the person, one made for another step, run, owner or address, used twice, late, or from another session; a password, code or recovery code offered instead; a bearer session; no CSRF value; approval and decline at once; a page inside another site.
- **Once only.** Two pick-ups at once on two API instances, one again after the answer was lost, a restart between any two states, a record that can't be written, the clock at each limit, and a run that never reports.
- **Tokens stay in their lane.** Each kind of credential against each route in the catalog, the helper's included; a second helper with the same token.
- **Tampering.** A task, plan, approval or helper row that was changed, moved to another owner or written by hand.
- **Endings.** Each row of §7, also while a request waits and between approval and pick-up.
- **The helper,** on real runners of the three systems: everything `keynest run` is tested for; a changed task file or watched file; a file changed after the last check, which is a known gap and recorded as such; a command that prints its environment plain, split and encoded, where the test shows what the window hides and that nothing of it reaches the server; time limits; Ctrl+C; and a server that answers with a command, a wrong plan or too many secrets.
- **The separate account,** on Linux and Windows runners: a program under the agent's account tries to read the command's environment, memory and files, and fails. The same test under one account succeeds, and the public page shows both results.
- **Off means off:** no route, tool or page, and no helper that connects. The second setting missing stops the start.

## Alternatives refused

- **The agent starts `keynest run` itself.** §1. It is the simplest and what several products do. It gives the agent a ticket that opens the password.
- **A run token for the agent.** Every secret of the token, at any time. ADR-0043 rules it out.
- **The agent proposes the command** and the owner approves that text. An owner would have to judge a shell line in a few seconds, and one with a hidden trick runs on their computer with their login.
- **Approving for an hour, or "always for this task".** Most convenient, and the yes would cover moments when something else has taken over the agent. It can be looked at again once there is experience.
- **Approving in the agent's window or in the helper's.** The agent can reach the first, and on the same account the second.
- **A mail or push message with an approval link.** It teaches the habit that a false page needs.
- **Changing the login by itself after each run,** and decoy logins that raise an alarm. Both stay ideas of the roadmap's Phase 10, each with its own ADR.

## Choices for the owner, with the maintainer's suggestions

1. **Where is the login used?** Suggestion: a helper on your computer that runs only commands you wrote down. The cost: you keep a small window open, and set up each command once. And while the helper runs under the same account as the agent, it protects against accidents and not against a hostile agent. The other way, Keynest's server making the web request, is stronger but works only for services with a web API, and it makes your server call addresses for an agent.
2. **Is a passkey the only way to approve?** Suggestion: yes. A fake page can't collect one. The cost: without a passkey, the feature can't be used. It also changes the accepted plan, which allowed a two-step code as well.
3. **What does the agent get back?** Suggestion: only whether the command worked, and its exit code. The cost: when a command fails, you read the error in the helper's window and tell the agent yourself. Sending the output would let the agent fix errors alone, but the output can hold the password in a form Keynest doesn't recognize, and it goes to the agent's company.

Accepting the design means building it in the steps above, off, with made-up logins only. The independent review comes before the first real one.

## References

- [ADR-0020](ADR-0020-agent-trust-boundaries.md), [ADR-0027](ADR-0027-shared-security-state.md), [ADR-0034](ADR-0034-passkeys.md), [ADR-0037](ADR-0037-zero-knowledge-study.md), [ADR-0038](ADR-0038-ai-plan.md), [ADR-0042](ADR-0042-any-ai-provider.md), [ADR-0043](ADR-0043-keynest-run.md), [ADR-0044](ADR-0044-read-only-agent-tools.md), [threat model](../../security/threat-model.md), [roadmap](../../contributing/project/roadmap.md) Phase 10 and M3, [IDEA-019](../../design/ideas/CATALOG.md#idea-019--grant-receipt-and-revoke).
- MCP 2026-07-28: [tools](https://modelcontextprotocol.io/specification/2026-07-28/server/tools), [authorization](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization), [elicitation](https://modelcontextprotocol.io/specification/2026-07-28/client/elicitation), [changelog](https://modelcontextprotocol.io/specification/2026-07-28/changelog). Read from copies stored in late October 2026.
- The other pages are linked where they are used, and are read again when the step that relies on them is built.
