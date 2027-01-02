# Agent runs API

The setup for [agent access you approve](../architecture/decisions/ADR-0047-agent-access-you-approve.md): helpers, the commands they report, and which connected agents may ask for a run. This is build step 1 of that design. **Nothing here runs a command or hands out a login yet,** there is no helper program to start, and Manager Web has no page for it.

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
| POST | `/agents/{id}/disallow` | Take that back |

Seeing and taking back work with any of the owner's sessions. The other four need a browser session.

**The three steps that give access take a passkey and nothing else.** No password, authenticator code or recovery code is taken, and a body with an unknown field is refused. Each step is two requests:

1. `POST /options` with the step: one of
   - `{"step":"helper","name":"Office PC"}` for a new helper, or `{"step":"helper","helper":"<id>"}` to start a known one again;
   - `{"step":"task","task":"<id>","version":3,"logins":{"DEPLOY_TOKEN":"<Vault item id>"}}`, where `version` is the one the list showed;
   - `{"step":"agent","agent":"<connection id>","days":1}`, with 1 or 7 days.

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
| 409 | `AGENT_RUN_ALLOWED_ELSEWHERE` | A task of this name is allowed on another helper |
| 409 | `AGENT_RUN_LOGIN_REFUSED` | A chosen item is gone, or is neither a website password nor an API token |
| 409 | `AGENT_RUN_DEMO_KEY`, `AGENT_RUN_CUSTODY_NOT_READY` | The installation's Vault key isn't ready for this |
| 413 | `AGENT_RUN_REQUEST_TOO_LARGE` | |
| 503 | `AGENT_RUN_FAILED` | Nothing changed. Trying later can help |

**A task** reads `NEW`, `ALLOWED` or `CHANGED`. Any change to its entry makes an allowed task `CHANGED`, and its logins are forgotten. One with `"readable": false` can't be opened, so it can only be taken away.

## For the helper

| Method | Path | Purpose |
| --- | --- | --- |
| POST | `/api/v1/helper/session` | `{"code":"keynest_start_…"}` answers `session`, `name` and `expiresAt`. A code works once, for 5 minutes. Every other one gets the same `401 HELPER_CODE_REFUSED` |
| POST | `/api/v1/helper/tasks` | The whole list of tasks, which replaces the last one. Answers the state of each name |
| POST | `/api/v1/helper/end` | End the session |

- **The session** goes in `Authorization: Bearer keynest_helper_…` and lasts at most 12 hours. It opens the last two routes and no other, and no other credential opens those. Requests from web pages are refused. `401` says nothing about why.
- **Tasks:** `{"tasks":[{"name":"deploy-website","program":"/usr/bin/node","arguments":["deploy.mjs"],"folder":"/home/ana/keynest-tasks","secrets":["DEPLOY_TOKEN"],"watch":["deploy.mjs"],"minutes":15}]}`. At most 20, under the rules of [the design](../architecture/decisions/ADR-0047-agent-access-you-approve.md#2-tasks-commands-the-owner-wrote-down). Besides those: at most 100 arguments of 4,096 characters each and 16,384 together, paths and watched files of at most 1,024 characters, and none of them on a network share. No text may hold control characters, line breaks, blanks other than a plain space, or characters that show as nothing. One broken entry refuses the whole list with `400 HELPER_TASKS_REFUSED`, and nothing changes.
- **Limits:** 30 requests a minute for each helper, and 300 for each network address. Using a code has the [ordinary limit](../operators/runtime.md#rate-limit-configuration). Over a limit the answer is `429` with `Retry-After`.

`AGENT_HELPER_START`, `AGENT_HELPER_END`, `AGENT_TASK_ALLOW` and `AGENT_ASK_ALLOW` show in the owner's Recent activity ([security events](../security/events.md)).
