# Agent tools

With this feature on, an owner can connect an AI agent, such as Claude Code, that may ask your Keynest for public password rules. This page is the operator side of [ADR-0044](../architecture/decisions/ADR-0044-read-only-agent-tools.md); see also the [API reference](../api/agent-tools.md) and the [account guide](../manager/account.md#connected-agents).

**What you take on.** A connected agent reads only what ships in the release: the built-in policies, the [site rules list](site-rules.md) and which tools exist. It can't reach the Vault, an account or a setting. You open one more public address, where a one-time code is exchanged for a token. What an agent reads goes to the company that runs its model.

**Not tried yet:** no real agent has connected to Keynest so far, only the test suite's own. An independent security review comes before agents may reach anything private, which this feature doesn't do.

## Turn it on

| Setting | Default | Effect |
| --- | --- | --- |
| `KEYNEST_AGENT_TOOLS_ENABLED` (`keynest.agent-tools.enabled`) | `false` | Owners may approve agents, and approved agents may use the tools |

1. Have [browser sessions](browser-sessions.md) on and `KEYNEST_BROWSER_ORIGIN` set to your HTTPS address. Without them Keynest refuses to start with this switch on, and says why.
2. Let your proxy pass one more address to the API ([below](#the-proxy)).
3. Set `KEYNEST_AGENT_TOOLS_ENABLED=true` and restart. The Compose files don't forward this setting, so add it to your own configuration.
4. Check the proxy: run the [HTTPS ingress checker](https-ingress.md) with `--agent-tools`.

A plain `http://localhost` installation can't use it, because browser sessions need HTTPS.

**Who can connect.** An agent on a person's own computer reaches any Keynest that computer can open. An agent hosted by a company reaches only a Keynest on the public internet.

## The proxy

Agents look for one document at the root of the site, outside `/api/v1`:

`/.well-known/oauth-authorization-server`

Your proxy must pass exactly that address to the API, with the same headers as `/api/v1`. Otherwise Manager Web answers it with its own page, which an agent can't read. Everything else an agent needs is under `/api/v1`. While the switch is off the API answers `404` there, so the rule can stay.

**Vercel:** [`vercel_proxy_config.py`](../../scripts/vercel_proxy_config.py) writes both rules. For a project set up by hand, see the [test deployment guide](test-deployment.md).

**nginx,** beside your existing block for `/api/v1/`:

```nginx
location = /.well-known/oauth-authorization-server {
    proxy_pass http://manager-api:8080;
    # Repeat the other lines of your /api/v1/ block here.
}
```

**Caddy,** in the matcher that already sends `/api/v1` to the API:

```text
@api path /api/v1 /api/v1/* /.well-known/oauth-authorization-server
```

If you use `reverse_proxy /api/* …` without a matcher, add a second line for `/.well-known/oauth-authorization-server` with the same target.

Only the Vercel rule is tested. The other two are examples, so run the checker after you add one.

**If you filter by address or browser,** note that agents aren't browsers: they send no `Origin`, and hosted ones come from their company's addresses. Don't put a sign-in of your own in front of `/api/v1/mcp` or `/api/v1/agents/`.

## Limits

| Counted per | Limit |
| --- | --- |
| Network address, all calls | 300 a minute |
| Connection | 60 a minute |
| Owner, all connections | 120 a minute |
| API instance | 10 calls at once |
| Network address, exchange and sign-out routes | [`KEYNEST_RATE_LIMIT_*`](runtime.md#rate-limit-configuration), 30 a minute by default |

The first four are fixed. Over a limit the answer is `429` with `Retry-After`.

## What is stored

- **Connections:** the owner, the agent's name and ID, its return address, when it was approved, when it ends and the day it was last used. The token is stored only as a digest, which is erased when the connection ends. An ended connection is kept for 90 days, or for your event retention time if you set a different one, and its owner sees the newest 50.
- **Agents an owner added by hand:** a name and a return address, at most 10 per owner.
- **Security events:** `AGENT_APPROVE`, `AGENT_CONNECT`, `AGENT_END` and `AGENT_CALL` ([events](../security/events.md)). A call names the tool, never the website asked about. Only the first call of each tool in an hour is recorded for each connection.

None of it goes into `.keynest` exports.

## End connections

- **One owner's:** they disconnect it under **Account settings → Connected agents**. Changing the password or signing out everywhere ends all of theirs.
- **Everyone's:** set the switch to `false` and restart. Every call is refused at once, and the start ends all connections. Turning it on again brings none of them back.
- **Another address:** when `KEYNEST_BROWSER_ORIGIN` changes, the next start ends connections made for the old one.

## Backups and going back a release

- **A restored database:** the recovery script that the [restore guide](database-migrations.md) requires deletes all connections.
- **Going back to a release before V35:** start once with the switch off first. The earlier release doesn't know about connections and wouldn't end them on a password change ([migration guide](database-migrations.md)).
- **More than one instance:** connections, limits and wrong answers are in the database, so they hold on every instance. Only the 10 calls at once are counted per instance.

## Agent runs, being built

[Agent access you approve](../architecture/decisions/ADR-0047-agent-access-you-approve.md) will let a connected agent ask for one run of a command its owner wrote down. Only the server side exists so far ([API](../api/agent-runs.md)): there is no helper program to start, no page, and no way for an agent to ask. Leave it off unless you work on Keynest.

| Setting | Default | Effect |
| --- | --- | --- |
| `KEYNEST_AGENT_RUNS_ENABLED` (`keynest.agent-runs.enabled`) | `false` | The routes of agent runs answer. Needs agent tools, browser sessions and passkeys |
| `KEYNEST_AGENT_RUNS_UNREVIEWED` (`keynest.agent-runs.unreviewed`) | empty | Must be exactly `made-up-logins-only`, or Keynest refuses to start with the setting above |

**Never use it with a real login.** Nobody outside the project has reviewed it. The second setting is there so that whoever turns it on has read this.

- **To end everything,** set the first setting to `false` and restart. Every helper's session, task and permission to ask is deleted, every open run ends, and turning it on again brings none of them back. The helpers' names and the receipts of past runs stay.
- **What is stored:** each helper's name, the commands from its task file, which Vault items a command may get, and for each run what was approved, all encrypted with the key that protects that owner's Vault. Start codes and sessions are stored only as digests. The commands can name folders and files on an owner's computer. A run's receipt keeps the names of the agent, the task, the helper and the logins for as long as [security events](../security/events.md) are kept, 90 days unless you changed it, also after the login itself is deleted.
- **Backups, and going back a release before V37:** see the [migration guide](database-migrations.md#going-back-to-a-release-before-v37).

## If an agent can't connect

| What you see | Likely reason |
| --- | --- |
| The agent reports that it found no sign-in or authorization server | The proxy doesn't pass `/.well-known/oauth-authorization-server` to the API. Run the checker with `--agent-tools` |
| The page says that this Keynest doesn't offer agent connections | The switch is off, or the API is an older release |
| The page says that it doesn't know the agent | The agent isn't on Keynest's list. Its owner can [add it by hand](../manager/account.md#connected-agents) |
| The page says that the address isn't listed for this agent | The agent's maker changed its return address, or someone else sent the request. Only if the owner started it, they can add the agent by hand, with the address its maker publishes |
| `403` on `/api/v1/mcp` | The request came from a web page, or a proxy added an `Origin` header |
| `401` on `/api/v1/mcp` after it worked | The connection ended. The owner sees why under **Past connections** |
