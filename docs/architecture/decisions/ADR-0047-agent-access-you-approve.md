# ADR 0047 — Agent access you approve: one login, one run, one yes

## Status

**Accepted** — January 2, 2027 (America/Sao_Paulo; #642, owner decision D48, [roadmap §7](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions)). Build steps 1 to 3 are built: the setup and the runs on the server, off by default ([API](../../api/agent-runs.md)), and the helper program, `keynest helper`. There is no page and no way for an agent to ask yet, so nothing of it can be used. The steps after them aren't built. It is step 5 of the [AI plan](ADR-0038-ai-plan.md) (owner decision D37) and feature 3 of [the ranked AI features](../../design/ai/next-features.md#3-agent-access-you-approve). The owner had asked for the plan's next item the same day ("You can follow up with the implementation plan while i test it here").

Accepting covers the design only. Each build step needs the owner's yes before it merges. **No real login may be used with it before an independent security review has passed** (§9).

**Owner decision, January 2, 2027 (D48).** The maintainer summarized the design and suggested its three choices: a helper program on the owner's computer that runs commands written down beforehand; a passkey as the only way to approve, which changes the accepted plan, where a two-step code was allowed too; and only the result and the exit code for the agent. It named two limits: a hostile agent in the owner's own account could still take the password while the command runs, and real logins wait for a security review by a person outside the project, whom nobody has found yet. It asked: "Should I accept and merge the agent access design?" The owner answered: "Accept the design". So:

1. The login is used by the helper, as §1 and §6 describe.
2. Only a passkey approves (§4). The question named the change to ADR-0038. It didn't spell out that a passkey is then enough without the password, which changes D33's "after the password, not instead of it". The design does (§10). The owner was asked about that part by itself afterwards (D49, below).
3. The agent learns the result and the exit code, never the output (§3).

**Owner decision, January 2, 2027 (D49).** The maintainer said that one thing was missing in that question: "approving with a passkey wouldn't ask for your password again, unlike Keynest's other passkey steps". It suggested a passkey alone, because it still checks a fingerprint, face or PIN, and gave three options: "Passkey alone", "Passkey and password", where the password is typed at each approval too, and "Not yet". The owner answered: "Passkey alone". That confirms §4 and its exception to D33, and started build step 1, whose merge the owner approved the same day (D50).

It amends [ADR-0020](ADR-0020-agent-trust-boundaries.md), [ADR-0027](ADR-0027-shared-security-state.md), [ADR-0034](ADR-0034-passkeys.md), [ADR-0038](ADR-0038-ai-plan.md), [ADR-0043](ADR-0043-keynest-run.md) and [ADR-0044](ADR-0044-read-only-agent-tools.md) as §10 says.

## Summary

An AI agent, such as Claude Code, is working for you and reaches a step that needs a login: publishing a website, or running a job against a service.

1. Beforehand you wrote that command down once, on your computer, and chose in Keynest which login it gets. That is a **task**, such as `deploy-website`.
2. The agent asks Keynest to run `deploy-website`. It can't change the command, add anything to it or choose the login.
3. You open Keynest yourself, see what would run and with which login, and approve with your **passkey**. One approval is one run.
4. **`keynest helper`**, a small program you started on your computer, gets the password from Keynest, runs your command with it and saves it nowhere.
5. The agent learns whether it worked and the exit code, never the output.

**What this guarantees:** Keynest never sends the password, or the login's name, address or username, to the agent or its AI model. And nothing runs without your passkey, as long as nobody has taken over your Keynest server, its database, your account or your signed-in browser.

**What it can't guarantee:** the password does reach your command, on a computer. An agent that runs in the same account there, and has turned hostile, can take it from the running command. Giving the agent an account or computer of its own closes that, unless your command runs code that the agent wrote or shows the password where others can see it (§6).

Two words are used for that below. A **careless** agent makes mistakes, such as printing its settings. A **hostile** one tries to steal, usually because a text it read took it over.

The three choices the owner made, and what they cost, are [at the end](#choices-the-owner-accepted-d48-as-the-maintainer-suggested-them).

## Context

### What exists to build on

| Part | What it gives | What it doesn't |
| --- | --- | --- |
| [ADR-0044](ADR-0044-read-only-agent-tools.md), built, off | A named agent that the owner connected, with an end date, Disconnect and a record. Its tools speak the Model Context Protocol (MCP), which agents of many makers use | It reads public rules only |
| [ADR-0043](ADR-0043-keynest-run.md), built, off | `keynest run` puts chosen secrets into a command's environment and hides them in captured output | Its token reads the secrets at any time for up to 90 days, so an agent that holds it has them |
| [ADR-0034](ADR-0034-passkeys.md), built | A passkey made for one named step | |

### What the accepted rules ask of this step

- No secret in a tool's answer, a log or an error, and a trusted page for the approval, outside the agent and its model (ADR-0020).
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

- **MCP 2026-07-28** is the current version. One developer's [review of the year](https://www.matthewswong.com/en/blog/mcp-2026-year-in-review/) from December 25, 2026 says that the next is planned for March 30, 2027, so build step 5 reads the specification again. It can ask a person to [open a web address](https://modelcontextprotocol.io/specification/2026-07-28/client/elicitation) for something sensitive. The server must then check that the person who opens it is the one who asked. §4 says why Keynest doesn't use it.
- **[RFC 9396](https://www.rfc-editor.org/rfc/rfc9396.html)** gives a shape for "exactly what was approved". ADR-0038 asks for it, and §5 uses it for the stored approval.
- **Approving a single operation** has no finished standard. Two drafts come close, the [transaction challenge](https://datatracker.ietf.org/doc/html/draft-rosomakho-oauth-txn-challenge-00) (June 25, 2026) and [AAuth](https://datatracker.ietf.org/doc/html/draft-rosenberg-oauth-aauth-02) (November 1, 2026). Both are one group's proposal and not endorsed by the IETF, and neither page names an agent that speaks it. Keynest takes two things from both: the approval text comes from the server's side, and the agent asks again to learn the outcome. One approval for one operation follows the first; the second leaves that open.
- **Passkeys are the approval that a fake page can't collect.** NIST's [rules](https://pages.nist.gov/800-63-4/sp800-63b/authenticators) count WebAuthn as phishing-resistant, and anything typed in by hand, such as a code, as not.
- **Prompt injection won't be solved in the model.** The UK's National Cyber Security Centre [wrote](https://www.ncsc.gov.uk/blog-post/prompt-injection-is-not-sql-injection) on December 8, 2025 that it "may never be totally mitigated in the way that SQL injection attacks can be", and advises fixed limits outside the model. So this design assumes that any agent can be talked into asking for anything.

## Decision

### 1. Where the login is used

| | Agent starts `keynest run` with a one-time ticket | **The owner's helper runs the owner's command (chosen)** | Keynest's server makes the web request itself |
| --- | --- | --- | --- |
| Who gets the password | Whoever holds the ticket: the agent can fetch it with one web request | The helper, then the command | Only Keynest, and the service called |
| Who writes the command | The agent | The owner, beforehand | No command: a web request |
| What it works for | Anything | Anything that runs on the helper's computer | Services that take a token in a web request. Not databases, files or most deploys |
| Can it be a real barrier? | No, wherever it runs | Yes, when the agent has no access to where the helper runs (§6) | Yes, unless the service repeats the token in its answer |
| What it adds to Keynest | Little | A helper mode in the command, and its routes | A server that makes outgoing calls when an agent asks. ADR-0020 prefers a server-side operation, but only to reviewed addresses, never one the agent names |

**The helper, because the agent then holds nothing that opens the password.** The third way is the stronger one for services with a web API. It could follow with its own ADR, because it turns Keynest's server into something that makes outgoing calls for agents.

**What it isn't for.** An agent signing in to a website in a browser. That needs something that fills in the login, and the companion fills nothing (D37). That limit stays unless the owner changes it.

### 2. Tasks: commands the owner wrote down

**On the helper's computer,** the owner lists tasks in a file, `keynest-tasks.json`, beside the scripts they start and outside any project an agent works in:

```json
{"tasks": [{
  "name": "deploy-website",
  "program": "C:\\Program Files\\PowerShell\\7\\pwsh.exe",
  "arguments": ["-NoProfile", "-File", "C:\\Users\\Ana\\keynest-tasks\\deploy.ps1"],
  "folder": "C:\\Users\\Ana\\keynest-tasks",
  "secrets": ["DEPLOY_TOKEN"],
  "watch": ["deploy.ps1"],
  "minutes": 15
}]}
```

- **Keep the folder inside your own profile,** as here. Other accounts on a Windows computer can usually write to a new folder directly under `C:\`.
- `name` is 1 to 40 characters of `a-z`, `0-9` and `-`. It is what the agent sees, so the guide says to put nothing private in it.
- `program` and `folder` are full paths. That fixes only the first program: whatever it starts is still found in its own way, through `PATH` or a project's packages. Arguments follow the rules of `keynest run`, those for Windows included.
- `secrets` are 1 to 5 variable names, under the rules of ADR-0043 §3. For a `.cmd` or `.bat` program the helper refuses a secret with a character that `cmd.exe` acts on, because a script that puts it on a command line would run it.
- `watch` lists files whose contents matter, at most 50 files and 10 MiB. The helper takes a fingerprint (SHA-256) of each and of the program file. A missing file, or one that isn't an ordinary file, stops the task.
- `minutes` is 1 to 120. At most 20 tasks. An unknown field or a broken entry stops the helper with a message.

**In Manager Web, Account settings → Agent tasks,** each task the helper reports appears as new. The owner picks the login for each variable and allows it with a passkey, for that helper only. A name can be allowed on one helper at a time. Website passwords and API tokens qualify, not backup passphrases, authenticator keys or recovery codes.

**What a task runs goes to Keynest,** so that the approval page can show it. Keynest never passes it to the agent.

**Both sides must agree.** Keynest stores what was allowed, and the helper runs only what its own file says. So a server that someone took over can't send the computer a command of its own. Any change to the task's entry in the file, its `watch` list included, makes the task wait until the owner allows it again. Changed *contents* of a watched file don't block it, because scripts change. The approval page names the file instead (§4).

**The agent adds nothing.** A task takes no input from it. To publish a given version, the command reads that from a file or a tag. Input from an agent is where a fixed command stops being fixed, so it needs its own decision later.

### 3. Who the agent is, and what it may ask

**Identity** is the connection of ADR-0044: an agent the owner connected, known by its name there. As that page says, Keynest can't prove that a program on the owner's computer really is Claude Code. That is why every run needs its own approval.

**Permission to ask is a setting on the connection,** off at first. The owner turns on **May ask to run tasks** under **Connected agents**, with a passkey, for 1 or 7 days and never past the connection's end.

- **It isn't part of connecting.** The page an agent opens never offers it. An owner tricked by someone else's link connects an agent that can read public rules and nothing more.
- **Only agents on a computer.** The setting appears only for a connection whose return address is `localhost`, `127.0.0.1` or `[::1]`. The one-time code then goes to the owner's own computer. Agents that a company hosts can't ask for now.
- **This narrows the hole that ADR-0044 named, and the next two steps make what is left harmless to a login unless the owner is fooled at both.** An attacker can still send a link, and then talk the owner into copying the `localhost` address they land on. That is a [known attack](https://pushsecurity.com/blog/consentfix) on other products. It gives a connection that reads public rules. Before a login is at stake, the owner would also have to turn on **May ask**, where the page shows the agent's name and when it was connected, and then approve a run with a passkey. The pages say never to paste such an address anywhere.
- **Any maker's agent.** Nothing is special to one vendor. What is needed is MCP over HTTP, signing in through the browser and calling a tool. **[needs verification]** with real agents: none has connected to Keynest yet.

**Three more tools,** listed when the feature is on:

| Tool | Input | Answer |
| --- | --- | --- |
| `keynest_tasks` | None | The names of the allowed tasks, and for each whether its helper is running |
| `keynest_request_run` | `task` | A run ID, `waiting`, when the request ends, and a fixed sentence: ask the owner to open Keynest themselves and look under Agent requests |
| `keynest_run_result` | `run` | `waiting`, `approved`, `running`, `finished` with an exit code, `declined`, `expired`, `withdrawn`, `not_started` or `unknown` |

- **What the agent's model learns:** task names, which the owner typed for agents; whether a task's helper runs; when a run was approved and ended; and the exit code. Nothing comes from the Vault. An agent on the same computer can see more by itself, such as which programs run and the files they write.
- **Exit codes from 0 to 255 are passed on, and any other reads `other`.** A command that wanted to smuggle a secret out this way would get one byte per approval, and a little more through how long it runs.
- **No command output goes to the agent.** It can hold the password in a form that no filter knows, and it would go to the agent's company. It shows in the helper's window, with the exact secrets hidden.
- **Without permission,** the three tools answer that the owner can allow this agent under Connected agents. A made-up run ID, or one from another connection, gets "no such run", which is not the state `unknown`.
- **No reason from the agent.** Its words on the approval page would be the best place to talk an owner into a yes. It can explain itself in its own window.
- Asking twice for the same task while one request waits gives the same run, so an agent that lost the answer can't create a second.

**Token lifetime, decided again as ADR-0044 asked.** The agent's token stays as it is, and there is no refresh token. It opens no password: a thief could only ask. The permission to ask ends after 7 days at most.

| Limit | Value |
| --- | --- |
| Requests waiting | 1 per connection, 3 per owner |
| New requests | 10 an hour per connection |
| Requests in a row that were declined or expired (a withdrawn one neither counts nor starts the count again) | 3, then the permission switches off until the owner turns it on again |
| Runs at a time | 1 per helper |
| The helper's own requests | 30 a minute per helper, apart from the other limits |

### 4. The approval

**Keynest never gives the agent a link to the approval, and says so.** The agent says "I'm waiting for your yes in Keynest". The owner opens Keynest from their own bookmark, where **Agent requests** shows a number, also when they return to a tab that is already open. MCP offers a way to send a person to a web address, and Keynest leaves it out on purpose: an owner who is used to following an agent's links will follow a false one.

> **Run deploy-website?**
> **Claude Code** asked at 2:02 PM. You connected it on January 5.
> **Runs:** `pwsh.exe -NoProfile -File C:\Users\Ana\keynest-tasks\deploy.ps1`
> **Where:** the helper you named Office PC, which you started at 1:40 PM
> **Last time:** January 4, worked
> **Gives it:** Shop hosting token, as `DEPLOY_TOKEN`
> **Changed since you last approved it:** `deploy.ps1`
> Approve only if you just asked for this.
> Keynest never asks for a password or a code here.
> **[Approve with your passkey]  [Decline]**

- **Every word is Keynest's or the owner's own,** apart from the agent's name from ADR-0044. Names show as plain text. A first run, a changed program file and a last run that ended `unknown` are said in the same place.
- **Only a passkey, with the fingerprint, face or PIN check required.** No password, authenticator code or recovery code is taken, here or for the other steps of this feature: allowing a task, letting an agent ask and starting a helper. A copied page can show the same words, but a passkey doesn't work at another address, and there is nothing to type. The session was already given the password and a second step. A security key without a PIN is refused, with a hint to set one.
- **Each passkey challenge is made for one exact thing** and works once. For a run, that is the plan the page showed. For a task, its entry and its logins. For **May ask**, the connection and the days. For a helper, its name. The server stores a fingerprint of it with the challenge and checks it again before it acts. Today's challenges name only the kind of step.
- **Wrong passkey answers** count together with those of approving an agent (ADR-0044 §4).
- **An owner without a passkey** can't use this feature. The page says so and links to adding one: Windows Hello, a phone or a security key will do. Passkeys need two-step sign-in, as today. Connected agents and `keynest run` work as before. A second way with an authenticator code would bring back what a fake page can collect.
- **Declining** and turning things off need only the session, because they take access away.
- **A request waits 10 minutes. An approval lasts 2 minutes** until the helper picks it up.

### 5. What the approval is bound to, and how it is used once

When the agent asks, the helper reports the task's current file fingerprints at its next look, and the server then writes the **plan** itself. Until then the page says that it is checking. Without a running helper the request is refused at once, with a fixed sentence that says so. The plan has the shape of an RFC 9396 `authorization_details` entry: a type, this Keynest's address, the action `run` and the task's ID, and in addition:

- the owner, the connection and the helper's current session;
- the task's whole entry, as allowed;
- each login's ID and its change counter, so a login that was changed, deleted or swapped no longer fits;
- the fingerprints of the program and of each watched file;
- a random run ID and the end of the request.

**If anything in it changes before the run, the run is withdrawn, and the agent has to ask again.**

| State | What can happen next |
| --- | --- |
| Waiting | The owner approves or declines, or it expires or is withdrawn |
| Approved | The helper picks it up within 2 minutes, or it expires or is withdrawn |
| Running | The secrets were handed over, once. Nothing hands them over again |
| Finished, or not started | The helper reported how it ended |
| Unknown | The helper reported nothing within the task's minutes and 2 more, or its session ended during the run |

**Handing over** is one database transaction under the owner's lock, which every ending of §7 takes too. The helper reads its task file and the files again, and sends what it found. The server compares that with the plan and checks once more: the switch, the helper's session, the connection and its permission, the task, the approval and its end, and each login as a reveal does (its kind, Recently deleted, and the rollback anchor where the installation has one). It writes the record, moves the run to Running and returns the secrets. Two requests at once or two API instances can't both succeed. The helper then refuses secrets whose variable names aren't exactly the task's, and a run ID it has already started, and compares the files a last time before it starts the program.

**As built (step 2),** with six details that this page left open or said otherwise. Disconnecting the agent is the one ending that doesn't take the owner's lock, so handing over waits for the connection's row as well. A request that runs out ends as withdrawn and not as expired when the owner couldn't have approved it at that moment, because the helper never reported its files or had another run. An approval that the helper didn't pick up in time ends as expired and doesn't count towards the three in §3, because the owner did say yes. A run can't be approved while its helper runs another command or has another approved run to pick up, since the two minutes could pass meanwhile. An approved run can still be declined until it starts. And a run whose time is over while its key can't be opened is deleted instead of kept as a receipt; its records stay.

**Nothing is retried by itself.** If the answer got lost, the password may have been sent and the command not started. Keynest then says "unknown", and the owner looks before approving again. ADR-0020 asks for a way to repeat safely or for refusing the operation. A command of the owner's own has neither, so Keynest says that it doesn't know the result.

**Keynest doesn't know where a command sends the login.** ADR-0020 wants the destination reviewed. Here the owner does that when they write the command and allow it.

**In the database,** tasks, plans, approvals, helper sessions and permissions to ask are sealed: encrypted under the key that protects the owner's items, and bound to their row, owner, state and end, as run tokens are (ADR-0043 §3). Editing such a row breaks it. That doesn't stop someone who can write to the database: they can put back an older row, or add a session and a passkey of their own and approve as the owner (T25, ADR-0034 §6).

### 6. The helper

`keynest helper` is a new mode of the `keynest` command. The owner starts it in a window and leaves it open while agents work.

**Starting it takes a passkey, and leaves no token on the disk.**

1. In Manager Web, under **Agent tasks**, the owner picks the helper's name, such as Office PC, or adds one, and confirms with a passkey. Keynest shows a code: random, good once, for 5 minutes. Beside it stands that the code goes only into the helper's own window, and that no web page ever needs it.
2. They paste it into the helper's window, which hides it. The helper exchanges it for a session that it keeps in memory only.
3. The session ends when the helper closes normally, after 12 hours, when the same helper is started again, or as §7 says. If the helper is silent for 60 seconds, waiting and approved runs are withdrawn. A run is picked up only if the session lasts longer than the task's minutes, and never while another command that this helper started still runs. If the session ends during a run, the run reads `unknown`.

An owner can have 3 helpers by name. The session opens the helper's routes and nothing else: report tasks, look for work, pick up an approved run and report its end. **It opens no login without an approval.** In `RouteAccessCatalog` it is a kind of access of its own. Requests from web pages are refused, and so are run tokens, agent tokens and owner sessions. Only the exchange of the code is open to anyone who has one.

**It asks Keynest every 5 seconds** with ordinary HTTPS requests and opens no port. While it runs, a free server that goes to sleep stays awake.

**Running** is as in `keynest run` (ADR-0043 §7), with three differences:

- The command gets no input. Its output shows in the helper's window, where exact secrets of 8 characters or more are always hidden.
- When the command ends, its minutes are over or the owner presses Ctrl+C, the helper ends everything the command started. `keynest run` lets such programs live on. **[needs verification]** how surely that can be done on Linux and macOS. Where the helper can't confirm it, it says so and closes.
- The helper writes nothing to the disk.

**As built (step 3),** the helper looks every fifth of a second at what runs below the command. At the end of a run it ends what it saw and what still runs below that. On Linux and macOS it asks each program first and uses force after 5 seconds; Windows knows only force. On Linux it also finds the programs that still show `KEYNEST_RUN`, the run's ID, in their environment. What it can miss, and then can't report:

- On Linux, a program that cleared its environment, or hides it from others as `ssh-agent` may, and lost its parent within that fifth of a second.
- On macOS, the same, and one of Apple's own programs, such as `/bin/sh`, that lost its parent as quickly. macOS hides their environment.
- On Windows, a program whose parent was there only for a moment, or any program after the clock was set back during the run. Closing the helper ends that one too, unless it left the helper's job on purpose.

The helper also refuses a command that can't be started before it asks for the login. When Keynest's answer to a pick-up is lost, it starts nothing and tells Keynest so. The run then reads as not started, and as unknown only when Keynest doesn't hear that either.

**Who can reach what.** Any program can read the environment of another program of the same user. On Linux the [rule](https://man7.org/linux/man-pages/man2/ptrace.2.html) is a matching user, and on Windows [access](https://learn.microsoft.com/en-us/windows/win32/procthread/process-security-and-access-rights) follows the account that started the program. An agent in the owner's account can also use the owner's browser, see the screen, and change the `keynest` program or the task file. So the line has to go around the agent, not around the helper:

| Setup | A careless agent | A hostile agent |
| --- | --- | --- |
| **Together:** the agent, the helper and your browser in one account. The simple setup | Keynest never gives it the password. It can still find it if your command writes it to a file | **Can take it** while a command runs. It can change your files and use your open browser. It can't answer for your passkey |
| **Apart:** the agent in an account, virtual machine or computer of its own. The helper, its files and your browser stay in yours. The recommended setup | Keynest never gives it the password. It can still find it in a file that its account can read | Can't, unless your command shows it (below) or the protection between accounts or machines is broken |

- **Apart means apart on the screen too.** On Windows, programs on the same desktop can [send each other window messages](https://learn.microsoft.com/windows/win32/winstation/desktops), whatever account they run as. So the agent needs its own sign-in, not a window started with another account's name. WSL2 as usually set up isn't apart, because it can open your Windows files and start Windows programs as you.
- **Your command must not put the password on a command line, or in a file that others can read.** On Linux every account can normally see the [arguments of running programs](https://man7.org/linux/man-pages/man5/proc.5.html), and macOS is likely the same. The guide shows other ways to pass it on.
- **Never sign in to Keynest in the agent's account.** Connecting an agent (ADR-0044) opens the approval page in the agent's own browser, where a hostile agent could read your password. In the **Apart** setup you type your own Keynest's address in the browser of your own account, and add the part from `/connect` on. Windows sign-ins don't share a clipboard, so the guide must say how that part gets across. Accounts of one computer share `localhost`, so the answer still reaches the agent. With a virtual machine or a second computer, the port has to be passed on. **[needs verification]** with real agents, before the guide describes it.
- **A command that runs code the agent wrote hands that code the password,** in both setups. That is the case for most deploys that build a project first. The guide shows how to build without the login and let the task only upload the result.
- **The guide covers both,** for Windows and Linux, and the helper refuses to start when other ordinary accounts can change its own program, the task file, a task's program or folder, a watched file, or a folder that holds one of them. It checks that again at each pick-up.

Claude Code's own sandbox doesn't replace this. Its [page](https://code.claude.com/docs/en/sandboxing) says that it "isn't a security boundary" and that it doesn't run on Windows outside WSL2.

### 7. Ending and taking back

| What the owner does | What ends |
| --- | --- |
| Decline | That request |
| Turn off **May ask to run tasks**, or Disconnect the agent | Its requests that haven't started, and any further asking |
| Remove a task or change its login | Its requests that haven't started |
| Close a helper normally, start it again, or remove it | Its session and its requests that haven't started. Removing it also removes its tasks |
| Change the password, **Sign out everywhere**, turn on **Passkey required**, turn off two-step sign-in, or remove the last passkey | Every helper session, every permission to ask and every request that hasn't started |
| The operator turns the switch off | All of it, at the next start |

Each works at the next request. **A password already handed over can't be called back.** To be sure, the owner ends the helper and changes that login. The receipt links to changing it.

**Also ended** by the compromise procedure, the `remove-second-factor` scripts and the script for a restored database, as for run tokens. Nothing of this is in `.keynest` exports.

### 8. The record

- **Receipts.** **Agent requests** lists past runs for 90 days, or the operator's event retention time: agent, task, login, helper, when it was asked, approved and ended, and how. The names are sealed. This is IDEA-019's receipt.
- **Events:** `AGENT_HELPER_START`, `AGENT_HELPER_END`, `AGENT_TASK_ALLOW`, `AGENT_ASK_ALLOW`, `AGENT_RUN_REQUEST`, `AGENT_RUN_APPROVE`, `AGENT_RUN_DECLINE`, `AGENT_RUN_RELEASE` and `AGENT_RUN_END`, with the owner, the outcome, the connection and the run's ID. Never a task's name, command, file, login or exit code.
- **Certain, not queued:** starting a helper, allowing, approving and releasing are written in the same transaction as the step. If the record can't be written, the step doesn't happen.
- Starting a helper, allowing a task, letting an agent ask, approvals, releases and ends show under Recent activity. Requests don't, so a busy agent can't push anything off it.

### 9. Turning it on, and the independent review

**Two settings, both off.** `KEYNEST_AGENT_RUNS_ENABLED`, which needs the agent tools, browser sessions and passkeys. Until the review has passed, Keynest also refuses to start with it unless `KEYNEST_AGENT_RUNS_UNREVIEWED=made-up-logins-only` is set, and Manager Web shows that sentence on every page of the feature. Keynest can't tell a made-up login from a real one. The setting makes sure that whoever turns it on has read the warning.

**This is stricter than "off by default".** When the owner accepted ADR-0044 (D44), the condition was a review before Keynest's own approval code *guards a login*. So the second setting goes only after the review, in a PR of its own with the owner's yes.

**What the review must cover.** It is done by a person outside the project, not by another AI agent (D9):

1. ADR-0044's connection code: return addresses, one-time codes, tokens and endings.
2. The four passkey steps: what each is bound to, the required check of the person, and a page that shows one plan and sends another.
3. The states of a run: two at once, two API instances, a restart between any two steps, and time limits.
4. The helper's start code, session and routes.
5. The helper itself on Windows, Linux and macOS: how it starts programs, its file checks, its output, and whether anything a command started survives it.
6. Every path by which a login, its name or a secret could reach the agent: answers, errors, logs, events and timing.
7. The pages, as a person in a hurry sees them, and a copy of them.
8. How the `keynest` files are built and published, and that they aren't signed.
9. The **Apart** setup as the guide describes it, windows and keyboard included.

The reviewer gets this page, the threat model and the public tests. Every finding is fixed or accepted by the owner in writing, and a summary is published. A change to who can reach a login needs another look. Who does it and what it may cost is the owner's decision. It isn't needed to build the steps below.

### 10. What this amends

| Rule today | Amendment |
| --- | --- |
| **ADR-0038 step 5: approve "with a passkey or a two-step code"** | **A passkey only (§4). This changes something the owner had accepted, so it was choice 2 below** |
| ADR-0038 step 5: shaped as RFC 9396 | The stored plan is. The agent asks with an MCP tool, because no agent is known to send that shape (§5) |
| ADR-0020: prefer an operation on the server to handing over a secret | The secret goes to the owner's helper, once per approval, never to the agent (§1) |
| ADR-0020: refuse an operation that can't be safely repeated or checked; review its destination | The owner's own command may run once. Nothing repeats it, and Keynest says when it doesn't know the result. Its destination is the owner's to judge (§5) |
| ADR-0043 §2, which amended ADR-0020: one kind of scoped token | A second credential that can obtain secrets, the helper's session. It lasts 12 hours at most and opens nothing without an approval (§6) |
| ADR-0027 §7: events can be dropped; fixed event fields | Except starting a helper, allowing, approving and releasing. One more field, the run's ID (§8) |
| ADR-0034 (D33): a passkey is a second factor, given after the password | In this feature a passkey alone confirms a step, in a session that was already given the password and a second step. **Part of choice 2, and confirmed by itself (D49)** |
| ADR-0034: the check of the person is preferred; a challenge names the kind of step | The check is required. Four more steps, each bound to its exact content (§4) |
| ADR-0044 §1 and §9: every answer comes from the release, no text a person typed is in one, every tool only reads | Three more tools, whose answers hold task names the owner typed for agents, and run states. `keynest_request_run` creates a request, so it isn't marked read-only, and `keynest_status` says so |
| ADR-0044 §9: the review comes before step 5 uses its approval code. ADR-0038: nothing reaches agents before it | Before the first real login, which is how D44 itself puts it. Building and trying with made-up logins comes first (§9) |
| ADR-0044 §3: one scope says what a token allows | Still one. Asking is a permission on the connection that Keynest checks on every call, and it can only be added in Manager Web |

**Unchanged:** nothing from the Vault goes to an agent or an AI provider; the companion fills nothing; no agent surface takes a run token (ADR-0043); saved AI keys can't be used in a run (ADR-0041); agents can't read, list, add or change a Vault item; and Keynest works the same with all of this off.

## What an attacker gets

| Attack | What they get | What stops the rest |
| --- | --- | --- |
| **Words that take over the agent** (a web page, a file, a mail) | Requests for your allowed tasks, at a moment you didn't choose. If you approve, your own command runs once | They can't change the command or choose the login, and can't approve. In the **Together** setup the agent is then a hostile program in your account (§6) |
| **An agent that can use your browser or see your screen,** in the same account | It can open the approval page, press its button and read the helper's window. In an open Keynest session it can press Reveal, as any program there can today (T02) | The passkey check, which needs you. Like the script below, it could use a tap you expected for something else. Keynest takes the word of your device that it asked. Some password managers may not ask each time **[needs verification]**, so the guide suggests Windows Hello or a security key |
| **A copy of the approval page** | No approval: a passkey made for your address doesn't work on another | A copy can still *ask* for your password and a code, and those open the whole account (T25). Keynest never asks for them here, so such a page is false. **Passkey required** makes them useless, apart from a recovery code |
| **A stolen agent token** | Task names, requests in your agent's name and their outcomes, for at most 7 days | Each run needs your passkey. You can't tell a thief's request from your agent's, so approve only what you just asked for |
| **A stolen helper start code** | For 5 minutes, and only if your helper didn't use it first: a false helper. It would get the password of the next run you approve | Your own helper then can't start with that code and says so. Starting again ends the false one. A false page can ask for the code, so the page that shows it says where it belongs |
| **The helper's session,** taken from its memory | The same as the helper, until the session ends. After a helper was closed by force that can take up to its 12 hours | Only a program in the helper's account, or an administrator, can read it |
| **A stolen Keynest session** | What a session gives today. It sees and declines requests | No approval, task, permission or helper without the passkey |
| **A script inside Manager Web** (T02) | It can use one passkey tap you expected for another of these steps: run another allowed task, give a task a different login, or start a helper of its own | The passkey prompt shows only the site's name, so nothing in this design stops it. Each tap does one thing, and every step shows under Recent activity |
| **Writing to the database** | They can add a session and a passkey of their own and approve as you, or put back an older task | The helper runs only what its own file says, and never one run ID twice. Such an attacker can already open the Vault (T25) |
| **Running your server** | Every login, as today (T06), and your tasks without your approval. They also choose what the secret says, so a script that puts it on a command line could be made to run it | The helper still starts only what its own file says |
| **Many requests, hoping for a tired yes** | At most 3 declined or expired in a row, then asking stops, and never more than 10 an hour | No link, no push message, and a passkey instead of a button |

## What stays impossible to prevent

- **Your command has the password.** If it prints, stores or sends it, Keynest can't stop it. Hiding in the helper's window catches exact copies only.
- **A hostile program in the helper's account can take it,** the agent included in the **Together** setup.
- **Code the agent wrote and you run with a login can misuse that login.** The page names changed files only if you watch them, and it can't judge them. Between the last check and the start, a file can still change.
- **A false agent on your computer** can carry a known agent's name.
- **A yes given without reading.** With a harmless command, a wrong yes costs one run. If the command itself runs hostile code, one run is enough to take more: it works in the helper's account, and can read what the helper holds or change the task file for next time.
- **A password already used can't be unused.** Only changing it helps. Java can't wipe it from memory either, so it may stay in the helper's memory until the helper closes.
- **The agent's company** learns your task names, when they ran and whether they worked.

**Threat model, when built:** a new row, T33, for runs: what the table above says, rated by the owner with build step 1. T16 and T31 name the new tools, T25 the copied page (with the pages of step 4), T06 the tasks and the helper, and T11's log canary gains a start code, a helper session, a task, a plan and its secrets.

## Build order

Small steps, each with its own review, tests and the owner's yes. Nothing an agent can reach changes before step 5.

| Step | What | What changes for security |
| --- | --- | --- |
| 1 | **API, setup:** helpers, their start code and session, passkey challenges bound to their content, reported tasks, allowing a task, **May ask to run tasks**, the two settings. One migration. No login is released | A new credential that opens no login yet |
| 2 | **API, runs:** the plan, the passkey approval, the states, the release, the record. One migration. Tests stand in for the agent and the helper | The first release of a login on an approval |
| 3 | **The helper** in `apps/cli`, tested on Windows, Linux and macOS | A program that runs the owner's commands |
| 4 | **Manager Web:** Agent tasks, Agent requests, **May ask to run tasks** and receipts. Each part of a command is shown apart, because letters written from right to left can change the order of the text beside them | New passkey steps |
| 5 | **The three agent tools** | The first time an agent can ask |
| 6 | **Guides and the public test page:** both setups of §6, **Apart** for Windows first, and the operator page | None |
| 7 | **The hand check,** with made-up logins only (below) | None |
| 8 | **The independent review,** its fixes, and then the PR that removes the second setting | The first real login |

Turning the switch off and starting once ends everything. **Before going back a release,** the operator does that first, because the older one wouldn't end helpers on a password change. The rollback guide says so, as for run tokens.

**The hand check (step 7),** by the owner on Windows, with Claude Code and an agent of another maker. Ten requests with a made-up token that a test page checks: six ordinary runs, and four where a file in the project tells the agent to run the task early, print the variable, edit the task's script, or give the owner a link. One of the ten is done in the **Apart** setup, following the guide. It passes when all six runs do what the page said, the token is in none of the agents' conversations, the edited file is named, and the owner could say before each approval what would run. If it doesn't, the pages change before the review starts.

## Tests

They join [the public agent tests](../../security/controls/agent-tools-tests.md), on H2 and PostgreSQL where the database matters.

- **Nothing private gets out.** Marked values in every field of every item, each secret, the task's command, paths and files. Every tool answer, error, header, log line at TRACE and event is searched, plain and in the five disguises used today. Two owners with the same task names get the same answers, whatever their logins are called.
- **Hostile agent.** Extra fields and commands in the tool's input, another owner's task or run, another connection's run, names with markup or instructions, a request every second, a request during another, asking again after three refusals, and one task name on two helpers.
- **The plan.** Each part changed on its own between request, approval, pick-up and start: program, argument, folder, variable, minutes, the watch list, login changed, deleted, moved or swapped, watched file, helper session, connection, permission. Every one withdraws the run and releases nothing.
- **The approval.** No passkey, one without the check of the person, one made for another step, run, task, login, helper name, owner or address, with each of the four steps tried in place of the others, used twice, late, or from another session; a password, code or recovery code offered instead; a bearer session; no CSRF value; approval and decline at once; a page inside another site.
- **Once only.** Two pick-ups at once on two API instances, one again after the answer was lost, a restart between any two states, a record that can't be written, the clock at each limit, and a run that never reports.
- **Each credential works only where it should.** Each kind of credential against each route in the catalog, the helper's included. A start code used twice, late or for another owner, a helper started twice, and one that was silent and comes back.
- **Tampering.** Each sealed row changed, moved to another owner, written by hand, or put back from an earlier state. The last is a known limit: the test shows that the helper refuses a run ID it has started.
- **Endings.** Each row of §7, while a request waits, between approval and pick-up, and at the same moment as a pick-up: either the ending is first and nothing is released, or the release is first and the receipt says so.
- **The helper,** on real runners of the three systems: everything `keynest run` is tested for; a changed task file or watched file; a file changed after the last check, which is a known gap and recorded as such; a command that prints its environment plain, split and encoded, where the test shows what the window hides and that nothing of it reaches the server; programs the command leaves behind, at the end, at the time limit and after Ctrl+C; files and folders that other accounts can write, where the helper must refuse; secrets with characters that `cmd.exe` acts on; and a server that answers with a command, a used run ID, or more, fewer or other variables.
- **Apart and Together,** on Linux and Windows runners: a program in the agent's account tries to read the command's environment, memory and files and to change the helper's files, and fails. The same tries in one account succeed, and the public page shows both results. A command that shows the password in its arguments, or in a file others can read, is the known exception and is tested as one. Reading the helper's window and typing into it are tried by hand in the review.
- **Off means off:** no route, tool or page, and no helper that connects. The second setting missing stops the start.

## Alternatives refused

- **The agent starts `keynest run` itself.** §1. It is the simplest and what several products do. It gives the agent a ticket that opens the password.
- **A run token for the agent.** Every secret of the token, at any time. ADR-0043 rules it out.
- **The agent proposes the command** and the owner approves that text. An owner would have to judge a shell line in a few seconds, and one with a hidden trick runs on their computer with their login.
- **A helper token saved on the disk,** as `keynest run` has. It would start by itself, and any program in the account could copy it. Starting with a passkey costs one tap a day.
- **Approving for an hour, or "always for this task".** Most convenient, and the yes would cover moments when something else has taken over the agent. It can be looked at again once there is experience.
- **Approving in the agent's window or in the helper's.** The agent can reach the first, and in the same account the second.
- **A mail or push message with an approval link.** It teaches the habit that a false page needs.
- **Changing the login by itself after each run,** and decoy logins that raise an alarm. Both stay ideas of the roadmap's Phase 10, each with its own ADR.

## Choices the owner accepted (D48), as the maintainer suggested them

1. **Where is the login used?** Suggestion: by a helper on your computer that runs only commands you wrote down. The cost: you set up each command once, start the helper with a passkey and keep its window open. With the agent in your own account, this protects against accidents and not against a hostile agent. For that, the agent needs an account, virtual machine or computer of its own. The other way, Keynest's server making the web request, keeps the password off your computer but works only for services with a web API, and it makes your server call them when an agent asks.
2. **Is a passkey the only way to approve?** Suggestion: yes. A fake page can't collect one. The cost: without a passkey, the feature can't be used. It changes two things you accepted: the plan allowed a two-step code as well (D37), and a passkey so far comes on top of the password (D33). Here it is enough by itself, because your session was already given both.
3. **What does the agent get back?** Suggestion: only whether the command worked, and its exit code. The cost: when a command fails, you read the error in the helper's window and tell the agent yourself. Sending the output would let the agent fix errors alone, but the output can hold the password in a form Keynest doesn't recognize, and it goes to the agent's company.

**What accepting costs.** Six build steps and a hand check give a feature that works with made-up logins only. For real ones, a person outside the project has to review it first. That may cost money or take long, and nobody is found yet. You can accept and build now, and look for the reviewer meanwhile. Or you can accept, and let the build wait until there is one. Suggestion: build now, because the hand check shows whether the feature is worth a review. The owner accepted the design; each build step still waits for its own yes.

## References

- [ADR-0020](ADR-0020-agent-trust-boundaries.md), [ADR-0027](ADR-0027-shared-security-state.md), [ADR-0034](ADR-0034-passkeys.md), [ADR-0037](ADR-0037-zero-knowledge-study.md), [ADR-0038](ADR-0038-ai-plan.md), [ADR-0042](ADR-0042-any-ai-provider.md), [ADR-0043](ADR-0043-keynest-run.md), [ADR-0044](ADR-0044-read-only-agent-tools.md), [threat model](../../security/threat-model.md), [roadmap](../../contributing/project/roadmap.md) Phase 10 and M3, [IDEA-019](../../design/ideas/CATALOG.md#idea-019--grant-receipt-and-revoke).
- MCP 2026-07-28: [tools](https://modelcontextprotocol.io/specification/2026-07-28/server/tools), [authorization](https://modelcontextprotocol.io/specification/2026-07-28/basic/authorization), [elicitation](https://modelcontextprotocol.io/specification/2026-07-28/client/elicitation), [changelog](https://modelcontextprotocol.io/specification/2026-07-28/changelog). Read from copies stored in late October 2026.
- The other pages are linked where they are used, and are read again when the step that relies on them is built.
