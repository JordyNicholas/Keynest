# How the agent tools are tested

An AI agent that an owner connects may read public password rules and nothing else ([ADR-0044](../../architecture/decisions/ADR-0044-read-only-agent-tools.md), [threat T31](../threat-model.md)). This page says which tests stand behind that, and which don't exist yet, so that you can run them and judge for yourself.

## Run them

With Java 21 or later and Maven, from the repository root:

```sh
mvn -pl apps/manager-api -am -Dsurefire.failIfNoSpecifiedTests=false "-Dtest=AgentPartsTest,AgentTools*Test,*AgentToolsHttpIntegrationTest,*RunTokenHttpIntegrationTest,*TwoInstanceTest" test
```

The PostgreSQL part starts a database in Docker, and is skipped without one. Every pull request runs all of them: the whole connection and the two-instance test on H2 and PostgreSQL, and the limits, the log search and the switch on H2 only.

## What they try

| Claim | How it is tried | Where |
| --- | --- | --- |
| **Nothing private gets out** | An account gets a marked value in each field of its items, and the tools' answers are searched for each of them, the name, username and password also encoded. Logs, with Keynest's and Spring's request and database logging at its most detailed, and security events are searched for the item's name, username and password, the account's password, and every one-time code, secret and token an agent was given. Two owners get the same answers, byte for byte | `AgentToolsHttpContract`, `AgentToolsLoggingTest` |
| **An agent's token opens one route** | The token is sent to every route in Keynest's catalog that needs a credential, and every other kind of credential to the agent's route | `AgentToolsHttpContract`, and for run tokens `RunTokenHttpContract` |
| **Nobody connects without the owner** | Requests without proof, with a wrong password or code, or with a passkey made for another step. Five wrong answers in a row, and eight at once, which never count as more than five. A session with too many wrong passwords | `AgentToolsHttpContract` |
| **A copied code is useless** | The one-time code is used late, twice, by another agent, with another secret or address, and by two exchanges at once | `AgentToolsHttpContract`, and on two API instances `TwoInstanceContract` |
| **The owner isn't sent elsewhere** | Return addresses with another host, path, scheme, user name or encoding | `AgentPartsTest`, `AgentToolsHttpContract` |
| **A connection ends when it should** | Its date, Disconnect, a password change, signing out everywhere, a removed agent, another Keynest address, the switch | `AgentToolsHttpContract`, `AgentToolsSwitchTest` |
| **One agent can't use up Keynest** | Each limit, a request that is still arriving, which holds no place, and a database that can't count | `AgentToolsLimitsTest` |
| **Off means off** | Every route answers `404`, and the start ends every connection | `AgentToolsSwitchTest` |
| **The whole journey** | In Chrome and Firefox over HTTPS, a signed-out owner opens the page, signs in with two steps, approves, and a script in the agent's place asks all three questions while the account holds passwords, an AI key and recovery codes. Then Cancel, a request that wants to return elsewhere, the page inside another site, and Disconnect | [`verify-browser-session.mjs`](../../../apps/manager-web/scripts/verify-browser-session.mjs) ([guide](../../operators/browser-sessions.md)) |

## Agent runs

[Agent access you approve](../../architecture/decisions/ADR-0047-agent-access-you-approve.md) is being built. Its server side is built: helpers, tasks and the permission to ask, and runs that an owner approves and a helper picks up ([threat T33](../threat-model.md)). No agent can ask yet, so in the tests a call to the service stands in for it. Run them with:

```sh
mvn -pl apps/manager-api -am -Dsurefire.failIfNoSpecifiedTests=false "-Dtest=AgentRun*Test,*AgentRunSetupHttpIntegrationTest,*AgentRunHttpIntegrationTest,*KeyringHelperTest" test
```

| Claim | How it is tried | Where |
| --- | --- | --- |
| **One passkey tap confirms one exact thing** | A challenge for one name, command, login, version, agent or number of days is used for another, each of the three steps in place of the others, and every ordinary step in place of each. Then used twice, late, from another session, from another owner's passkey, and without a fingerprint, face or PIN. A command changes between the page and the tap | `AgentRunSetupHttpContract` |
| **Nothing else confirms** | A password, a code or a recovery code is offered, a session that isn't a browser's, a request without the CSRF value or from another site. Six wrong answers at once count as five | `AgentRunSetupHttpContract` |
| **A start code works once** | Used twice, three times at once, late, and after a newer one. Every refusal reads the same | `AgentRunSetupHttpContract` |
| **Each credential works only where it should** | A helper's session and start code against every route in the catalog that needs a credential, and every other kind of credential against the helper's routes | `AgentRunSetupHttpContract`, `AgentToolsHttpContract`, `RunTokenHttpContract` |
| **Rows someone changed give nothing** | A state, an end date or a sealed value edited in the database, or taken from another owner | `AgentRunSetupHttpContract` |
| **It ends when it should** | Its time, each change to how the owner signs in, the switch, a data key rotation, the compromise procedure and the recovery scripts | `AgentRunSetupHttpContract`, `AgentRunSwitchTest`, `KeyringHelperContract`, the recovery tests |
| **No access is given without its record** | The database can't write the event: no helper starts, no task or agent is allowed, and no helper's session is ended by its owner, by itself or by a password change. The same code and tap work afterwards. Taking back a task or a permission, and the switch, write no event | `AgentRunSetupHttpContract` |
| **Nothing private gets out** | Every case again with logging at its most detailed, searched for codes, sessions and their digests, helper, task and variable names, a command, the password and a login | `AgentRunLoggingTest` |
| **Off means off** | Every route answers `404`, and a start without what the feature needs stops | `AgentRunSwitchTest` |

And for a run:

| Claim | How it is tried | Where |
| --- | --- | --- |
| **One approval is one plan** | Sixteen things are changed one at a time, once between the page and the tap and once between the approval and the pick-up: the login's password, name or presence, another login, the task taken back, allowed again or changed in the file and back, the permission, the connection, the helper closed, started again, removed or silent, and the password. Each withdraws the run and hands over nothing. Then each file's fingerprint and the entry itself at the pick-up | `AgentRunHttpContract` |
| **One tap approves one run** | A challenge for one run is used for another, for each setup step, and the other way round; from another session, from another owner's passkey, without a fingerprint, face or PIN, with a password or code beside it, and twice | `AgentRunHttpContract` |
| **The secrets go out once** | Three pick-ups at once, one again after the answer, and a pick-up at the same moment as a decline, a password change, the permission turned off or the agent disconnected. A pick-up during a disconnect waits for it. Either nothing goes out, or the record says that it did | `AgentRunHttpContract` |
| **Nothing goes out without its record** | The database can't write the event: no approval and no pick-up, and both work afterwards | `AgentRunHttpContract` |
| **Every state ends by itself** | Ten minutes, with and without the files, two minutes, and the task's own minutes with two more; then the result is unknown, and a late report doesn't change it | `AgentRunHttpContract` |
| **An agent can't wear its owner out** | A second request while one waits, a fourth for one owner, an eleventh in an hour, and a fourth after three without a yes. Three whose files never came don't count, and one that runs out while the helper has another run is withdrawn | `AgentRunHttpContract` |
| **Nobody else's run** | Another owner, another agent and another helper of the same owner see, approve, pick up and end nothing | `AgentRunHttpContract` |
| **The agent learns nothing of the Vault** | Two owners with different logins get the same answers, compared as text | `AgentRunHttpContract` |
| **Rows someone changed release nothing** | A waiting run marked as approved, a longer end, a run moved to another owner or helper, an edited receipt | `AgentRunHttpContract` |
| **Nothing private gets out** | Every case again with logging at its most detailed, searched for the released secret, its name, the command and the files | `AgentRunReleaseLoggingTest` |

And for the helper program, on Linux, Windows and macOS:

| Claim | How it is tried | Where |
| --- | --- | --- |
| **It runs only its owner's file** | A server names a task that isn't in the file, a run it started before, an address as a run's ID, and answers with more, fewer, other or broken secrets, a redirect, an error or nothing | `HelperTest` |
| **It runs what was approved** | A watched file changes while the login is picked up, the task file changes or breaks, a file is missing | `HelperTest` |
| **Others can't change what it runs** | A file, a folder, a folder above it and a link on the way that others can write, before the start and before a pick-up. On Windows the same through access lists | `FileRightsTest`, `HelperTest` |
| **What a command started ends with it** | A command's child and grandchild after Ctrl+C, a program that a command left behind, a command past its time, and both of these while the window is paused. Programs that ended are forgotten, because their numbers are soon another program's, and on Windows older programs that name such a number as their parent are left alone (with made-up programs). What can be missed is in [ADR-0047 §6](../../architecture/decisions/ADR-0047-agent-access-you-approve.md#6-the-helper) | `HelperTest` |
| **Stopping stops** | Ctrl+C while the login is picked up, and while the server doesn't answer: nothing starts, and the helper is gone within seconds | `HelperTest` |
| **The window hides the login** | A command that prints its environment; exact secrets of 8 characters or more only | `HelperTest` |

Run them with `mvn -pl apps/cli test`.

**Known limits.** An older row that is put back whole, such as a command allowed before, is accepted as it was then. So is an approved run put back after its pick-up: Keynest would hand the same login to the same helper again, and the record shows both. A test shows this. The helper of build step 3 refuses a run it has already started.

## What they don't show

- **A real agent.** A script plays the agent everywhere. No agent, such as Claude Code, has connected yet.
- **The protocol's own tests.** The official conformance suite and client aren't used, so only Keynest's own tests say that it speaks the protocol correctly.
- **Safari.** Its check runs with the feature off.
- **A passkey approval in a real browser.** It runs in the page's and the API's own tests only.
- **An outside look.** No independent security review has been done. One is due before an agent may reach anything private.
