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

## Agent runs, the setup

[Agent access you approve](../../architecture/decisions/ADR-0047-agent-access-you-approve.md) is being built. Its first step sets up helpers, tasks and the permission to ask, and releases no login ([threat T33](../threat-model.md)). Run its tests with:

```sh
mvn -pl apps/manager-api -am -Dsurefire.failIfNoSpecifiedTests=false "-Dtest=AgentRun*Test,*AgentRunSetupHttpIntegrationTest,*KeyringHelperTest" test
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

Known limit: an older row that is put back whole, such as a command allowed before, is accepted as it was then.

## What they don't show

- **A real agent.** A script plays the agent everywhere. No agent, such as Claude Code, has connected yet.
- **The protocol's own tests.** The official conformance suite and client aren't used, so only Keynest's own tests say that it speaks the protocol correctly.
- **Safari.** Its check runs with the feature off.
- **A passkey approval in a real browser.** It runs in the page's and the API's own tests only.
- **An outside look.** No independent security review has been done. One is due before an agent may reach anything private.
