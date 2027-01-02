# Agent runs API

The server's side of [agent access you approve](../architecture/decisions/ADR-0047-agent-access-you-approve.md): helpers, the commands they report, which connected agents may ask, and the runs that an owner approves. These are build steps 1 and 2 of that design, and the helper program is step 3. **No agent can ask for a run yet:** its tools come later, and so do the pages in Manager Web.

Off unless `KEYNEST_AGENT_RUNS_ENABLED=true`, which needs [more than that](../operators/agent-tools.md#agent-runs-being-built). While off, every route on this page answers `404 {"error":"agent_runs_off"}`.

## For the owner

All paths are under `/api/v1/account/agent-runs`.

| Method | Path | Purpose |
| --- | --- | --- |
| GET | (the path itself) | `helpers`, `tasks` and `agents`: the connected agents on the owner's own computer, each with `mayAskUntil`. Also `unreviewed`, the sentence every page must show |
| POST | `/options` | Passkey request options for one step, named in the body (below) |
| POST | `/helpers/start` | Start a helper: answers a `code` for its window, once |
| POST | `/helpers/{id}/remove` | End a helper's session and delete it with its tasks |
| POST | `/tasks/{id}/allow` | Allow a task with the logins it gets |
| POST | `/tasks/{id}/disallow` | Take that back |
| POST | `/agents/{id}/allow` | Let a connected agent ask for runs |
| POST | `/agents/{id}/disallow` | Take that back, with its requests that haven't started |
| GET | `/runs` | `open` runs and the latest 100 `ended` ones ([below](#runs)) |
| POST | `/runs/{id}/approve` | Approve one run |
| POST | `/runs/{id}/decline` | Decline one that hasn't started, also after approving it |

Seeing, declining and taking back work with any of the owner's sessions. The other five need a browser session.

**The four steps that give access take a passkey and nothing else.** No password, authenticator code or recovery code is taken, and a body with an unknown field is refused. Each step is two requests:

1. `POST /options` with the step: one of
   - `{"step":"helper","name":"Office PC"}` for a new helper, or `{"step":"helper","helper":"<id>"}` to start a known one again;
   - `{"step":"task","task":"<id>","version":3,"logins":{"DEPLOY_TOKEN":"<Vault item id>"}}`, where `version` is the one the list showed;
   - `{"step":"agent","agent":"<connection id>","days":1}`, with 1 or 7 days;
   - `{"step":"run","run":"<id>","version":2}`, where `version` is the one the list showed.

   The answer's `passkey` is for `navigator.credentials.get()`.
2. The step's own route with the same fields, without `step` and the ID in the path, and with `passkey`: the browser's answer as a JSON string.

The challenge is made for exactly those values and for the task as Keynest has it at that moment. It works once, for five minutes, in the same browser session. If a value or the task changes in between, the step is refused. The device must check a fingerprint, a face or a PIN.

| Status | `error` | Meaning |
| --- | --- | --- |
| 400 | `AGENT_RUN_INVALID_REQUEST` | A field is missing, unknown or not allowed, or a variable has no login of its own |
| 401 | `AGENT_RUN_SESSION_ENDED` | The session ended, or the password changed meanwhile |
| 403 | `AGENT_RUN_BROWSER_SESSION_REQUIRED` | This step needs a browser session |
| 403 | `AGENT_RUN_PASSKEY_INCORRECT` | Not the owner's passkey, or its challenge was made for something else, used or too old |
| 403 | `AGENT_RUN_PERSON_NOT_CHECKED` | The passkey was right, but the device checked no fingerprint, face or PIN. Doesn't count as wrong |
| 403 | `AGENT_RUN_CLOSED` | Five wrong answers in a row, counted together with [approving an agent](agent-tools.md). Open again after the next browser sign-in |
| 404 | `AGENT_RUN_NOT_FOUND` | The owner has no such helper, task or agent, or the agent isn't on their own computer |
| 409 | `AGENT_RUN_PASSKEY_NEEDED` | The owner has no passkey |
| 409 | `AGENT_RUN_NAME_TAKEN`, `AGENT_RUN_TOO_MANY_HELPERS` | Another helper has this name, or there are already 3 |
| 409 | `AGENT_RUN_TASK_CHANGED` | The task isn't the one the owner was shown any more |
| 409 | `AGENT_RUN_CHANGED`, `AGENT_RUN_STILL_CHECKING` | The run isn't as the owner was shown it, or its helper hasn't reported the files yet |
| 409 | `AGENT_RUN_OVER` | The run was answered already, withdrawn, or has run out |
| 409 | `AGENT_RUN_HELPER_BUSY` | The helper runs another command, or has another approved run to pick up |
| 409 | `AGENT_RUN_ALLOWED_ELSEWHERE` | A task of this name is allowed on another helper |
| 409 | `AGENT_RUN_LOGIN_REFUSED` | A chosen item is gone, or is neither a website password nor an API token |
| 409 | `AGENT_RUN_DEMO_KEY`, `AGENT_RUN_CUSTODY_NOT_READY` | The installation's Vault key isn't ready for this |
| 413 | `AGENT_RUN_REQUEST_TOO_LARGE` | |
| 503 | `AGENT_RUN_FAILED` | Nothing changed. Trying later can help |

**A task** reads `NEW`, `ALLOWED` or `CHANGED`. Any change to its entry makes an allowed task `CHANGED`, and its logins are forgotten. One with `"readable": false` can't be opened, so it can only be taken away.

## Runs

An open run as its owner sees it: `task`, `agent`, `helper`, the whole command (`program`, `arguments`, `folder`, `watch`, `minutes`), and under `logins` the item and its title for each variable, never a secret. `lastApproved` is the last run of the same task that the owner approved, `null` for the first, and `programChanged` and `changedFiles` say what has other content since. An ended run keeps the names, the times and the `exitCode`.

| `state` | Meaning | It ends by itself |
| --- | --- | --- |
| `ASKED` | The helper hasn't reported the files yet, so it can't be approved | 10 minutes after the request, as `WITHDRAWN` |
| `WAITING` | The owner can approve or decline | 10 minutes after the request, as `EXPIRED` |
| `APPROVED` | The helper can pick it up | After 2 minutes, as `EXPIRED` |
| `RUNNING` | The logins were handed over | After the task's minutes and 2 more, as `UNKNOWN` |
| `FINISHED`, `NOT_STARTED` | The helper said so | |
| `DECLINED`, `EXPIRED`, `WITHDRAWN` | No login was handed over | |
| `UNKNOWN` | A login was handed over, and Keynest doesn't know what came of it | |

**A run is withdrawn when anything it rests on changes:** the task or its entry in the file, a login, the permission to ask, the agent's connection, the helper's session, a watched file, or a helper that is silent for 60 seconds. Changing it back doesn't bring the run back. A login that is deleted and recovered before anything looked at the run is the same login, and the run goes on.

**What an agent may do** is decided here, though no route leads there yet: name a task, and ask how its own run stands. It learns `waiting`, `approved`, `running` or how it ended, with an exit code from 0 to 255, and until the run starts also when the request runs out. It never learns a name or a value from the Vault. It can guess a little: a task that it knew is gone once its login is deleted, and a run that is withdrawn may mean that the login changed. One request waits per agent and three per owner, and an agent makes at most 10 an hour. Asking again for the same task while one waits gives the same run. After three in a row that were declined or ran out, the permission to ask ends until the owner gives it again. One that ran out while the helper was busy with another run is withdrawn and doesn't count, because the owner couldn't approve it.

## For the helper

| Method | Path | Purpose |
| --- | --- | --- |
| POST | `/api/v1/helper/session` | `{"code":"keynest_start_…"}` answers `session`, `name` and `expiresAt`. A code works once, for 5 minutes. Every other one gets the same `401 HELPER_CODE_REFUSED` |
| POST | `/api/v1/helper/tasks` | The whole list of tasks, which replaces the last one. Answers the state of each name |
| POST | `/api/v1/helper/end` | End the session |
| POST | `/api/v1/helper/work` | What waits for this helper: `check` lists runs whose files it should report, `ready` an approved one to pick up. Asked every 5 seconds |
| POST | `/api/v1/helper/runs/{id}/files` | What the helper finds on its computer for a run in `check` |
| POST | `/api/v1/helper/runs/{id}/pick-up` | The same, read again, for the run in `ready`. Answers `secrets`, one for each variable, **once** |
| POST | `/api/v1/helper/runs/{id}/end` | `{"started":true,"exitCode":0}` or `{"started":false}`. Answers the state the run has now |

- **The session** goes in `Authorization: Bearer keynest_helper_…` and lasts at most 12 hours. It opens every route here but the first and no other, and no other credential opens those. Requests from web pages are refused. `401` says nothing about why.
- **Tasks:** `{"tasks":[{"name":"deploy-website","program":"/usr/bin/node","arguments":["deploy.mjs"],"folder":"/home/ana/keynest-tasks","secrets":["DEPLOY_TOKEN"],"watch":["deploy.mjs"],"minutes":15}]}`. At most 20, under the rules of [the design](../architecture/decisions/ADR-0047-agent-access-you-approve.md#2-tasks-commands-the-owner-wrote-down). Besides those: at most 100 arguments of 4,096 characters each and 16,384 together, paths and watched files of at most 1,024 characters, and none of them on a network share. No text may hold control characters, line breaks, blanks other than a plain space, or characters that show as nothing. One broken entry refuses the whole list with `400 HELPER_TASKS_REFUSED`, and nothing changes.
- **Files:** `{"task":{…},"program":"<sha256>","watched":{"deploy.mjs":"<sha256>"}}`, with the task's whole entry as in the file now and the SHA-256 of the program and of each watched file, in lower-case hexadecimal.
- **At a pick-up** everything is compared with what the owner approved. `409 HELPER_RUN_WITHDRAWN` means that something changed and the run is over. `409 HELPER_RUN_NOT_READY` means that this helper has no such run to pick up now, and also answers a second pick-up. After a `503` nothing was handed over, and the helper can try again while the approval lasts. If no answer came at all, the logins may have been handed over, and the helper must not start the command. It can then say `{"started":false}`, and otherwise the run ends as `UNKNOWN`.
- **Limits:** 30 requests a minute for each helper, and 300 for each network address. Using a code has the [ordinary limit](../operators/runtime.md#rate-limit-configuration). Over a limit the answer is `429` with `Retry-After`.

`AGENT_HELPER_START`, `AGENT_HELPER_END`, `AGENT_TASK_ALLOW`, `AGENT_ASK_ALLOW`, `AGENT_RUN_APPROVE`, `AGENT_RUN_RELEASE` and `AGENT_RUN_END` show in the owner's Recent activity ([security events](../security/events.md)).
