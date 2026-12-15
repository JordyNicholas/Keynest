# Running more than one instance

Keynest can run several API instances behind one load balancer when the keyring is off and every instance uses the same PostgreSQL database. With the keyring on, which is the default, an installation runs one API instance. This page is the operator side of [ADR-0027](../architecture/decisions/ADR-0027-shared-security-state.md).

| Keyring | Instances | Why |
| --- | --- | --- |
| On (`KEYNEST_KEYRING_ENABLED=true`, the default) | One per installation | The keyring file, the data key cache and the rollback anchor live in one state directory. A second keyring-on instance on the same database waits up to 65 seconds for the [installation claim](keyring.md#the-state-directory) and then refuses to start. |
| Off (`KEYNEST_KEYRING_ENABLED=false`, environment vault key) | Several | Everything instances must agree on is in the database. |

Shared key custody for several keyring-on instances is a later design (ADR-0027 §8).

## Requirements

- **PostgreSQL.** Every instance points at the same database. The H2 configurations are for one local process.
- **The same release on every instance.** An instance older than this release keeps its rate limits, sign-in budgets and restore plans in memory, so it does not share them. During a rolling update, follow the [migration notes](database-migrations.md) for when every old instance must stop first.
- **The same vault key.** Every instance has the same `KEYNEST_VAULT_KEY_HEX` and `KEYNEST_VAULT_KEY_ID`. An instance with another key cannot read items the others wrote.
- **The same settings.** Rate limits, sign-in throttling, trusted proxies, browser sessions and security event retention must match on every instance. Each instance applies its own values, so a mismatch gives different answers depending on which instance a request reaches.
- **Trusted proxies.** Set `KEYNEST_RATE_LIMIT_TRUSTED_PROXIES` to the load balancer's network ([reverse proxies](web-deployment.md#reverse-proxies-and-rate-limit-identity)). Otherwise every request seems to come from the load balancer and all clients share one rate limit.

## What the instances share

These live in the database, so they hold across instances and survive a restart:

| What | Where | ADR-0027 |
| --- | --- | --- |
| Client and route rate-limit windows | `rate_limit_windows` | §2 |
| Sign-in failure budgets and known networks | `login_budgets`, `login_known_clients` | §3 |
| Reviewed restore plans: a plan made on one instance is applied once, on any instance | `restore_plans` | §4 |
| Installation-wide scheduled jobs: one instance runs each job at a time | `job_leases` | §6 |
| Security events, kept 90 days by default | `security_events` | §7 |
| Sessions, accounts and vault items | as before | |

## What stays per instance

These limit CPU and memory on one host. With several instances the total is the number of instances times each limit:

- Argon2 password-work slots, including the slot kept for signed-in owners and the two-slot limit per owner.
- The in-flight sign-in limits: one attempt at a time per identity and network, and two per identity, which stop parallel guessing within a process.
- AI admission, and the export, backup and restore slots.

Each of these guards is also covered by a database lock where it keeps one owner's data consistent ([availability controls](../security/controls/availability.md#one-at-a-time-guards-with-more-than-one-instance-adr-0027-5)), so a higher total changes capacity, not correctness. Keep a rate limit at the edge (load balancer or CDN) as the outer bound.

## When to run one instance

- **First-owner setup.** Each instance prints its own setup token, so run one instance until the first owner exists.
- **Switching browser sessions on or off.** Stop every instance first ([browser sessions](browser-sessions.md#switch-and-rollback-single-instance)).
- **Cookie browser sessions are not verified with more than one instance** (threat model T02). They are expected to work, because sessions live in the database, but until that is checked, run one instance or keep the Web on bearer sessions (`KEYNEST_SESSION_TRANSPORT=bearer`) if you need the browser-session evidence to hold.
- **Keyring commands.** These need the keyring on, so the installation already runs one instance ([keyring](keyring.md)).

## When the database is unavailable

- Rate-limited routes, including sign-in, answer `503` until the database is back.
- Security events are dropped and counted, with one warning a minute at most. Their log lines are still written ([security events](../security/events.md#events-kept-in-the-database-adr-0027-part-7)).
- Leased jobs skip their run and try again at the next interval.

## Checks after a deploy

- Every instance logs the same Flyway version at startup.
- With the keyring off, no instance logs `Installation claim taken`. With the keyring on, exactly one does.
- `SELECT job_name, lease_until FROM job_leases;` shows jobs being claimed, and no job has a lease far in the future.
- A sign-in refused for too many failures on one instance is refused on the others too.

## Evidence

`TwoInstanceContract` starts two whole API servers on one database and reaches them over HTTP. It shows that sign-in failures and known networks, rate-limit windows, restore plans, job leases and security events are shared, and that a second keyring-on process starts only once the first stops. It runs on H2 locally and on PostgreSQL in CI. `InstallationClaimContract` covers the claim's renewal, takeover and fencing.
