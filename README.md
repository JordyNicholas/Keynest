# Keynest

**Self-hosted password vault and embeddable Java password tools.**

Java 21 · Spring Boot 4 · Angular 22 · PostgreSQL · AES-256-GCM Seal · Apache-2.0

[![CI](https://github.com/JordyNicholas/Keynest/actions/workflows/ci.yml/badge.svg)](https://github.com/JordyNicholas/Keynest/actions/workflows/ci.yml)
[![v0.2.0](https://img.shields.io/badge/release-v0.2.0-0A7EA4)](https://github.com/JordyNicholas/Keynest/releases/tag/v0.2.0)
[![Java 21](https://img.shields.io/badge/Java-21-ED8B00?logo=openjdk&logoColor=white)](https://docs.oracle.com/en/java/javase/21/)
[![Angular 22](https://img.shields.io/badge/Angular-22-DD0031?logo=angular&logoColor=white)](https://angular.dev/)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue.svg)](LICENSE)

[Homepage](https://keynest-manager.vercel.app) · [Docs](docs/README.md) · [Security model](docs/security/overview.md) · [Releases](https://github.com/JordyNicholas/Keynest/releases)

## Overview

Keynest is an open-source, self-hosted password manager and a small set of
independent Java libraries. People who run their own instance use **Manager**
(Angular web UI + Spring Boot API + PostgreSQL) to generate, store, rotate,
and back up credentials. Developers embed the same **policy**, **generate**,
and **Seal** APIs that Manager uses, without Spring, a database, or an AI
provider.

The server opens saved secrets. That is deliberate: Keynest is
**server-managed**, not zero knowledge. Trust the machine that runs the API
and the browser you use. Core Vault and tools work with AI disabled. Optional
policy explanation uses a request-scoped, user-supplied provider key and is
off unless an operator turns it on. Google Gemini is the only provider tried
with a real key.

This README describes **`main`**. The latest published source tag is
[v0.2.0](https://github.com/JordyNicholas/Keynest/releases/tag/v0.2.0)
([what changed, and the upgrade from 0.1.1](docs/releases/0.2.0.md)). `main` can also hold
[unreleased changes](CHANGELOG.md#unreleased). Distribution is source-based:
there is no Maven Central artifact, no extension-store listing, and no hosted
vault service. The [public homepage](https://keynest-manager.vercel.app) is
Manager Web from `main` (generate and check run in the browser). Its sign-in
leads to the maintainer's test instance, which holds synthetic data only and
has no open sign-up. It is not a hosted vault, so don't enter real passwords
there.

**On `main` today:**

- **Public homepage tools.** Generate (20 characters, Web Crypto) and check
  under the packaged default policy `keynest.default.v1` in the browser. Values
  are not sent to the API. Direct links: `/#generator`, `/#check`.
- **Owner-scoped Vault.** Five item kinds (website login, backup passphrase,
  API token, authenticator key, recovery codes); search; reveal; rotate;
  expiry; password-health report; passphrase-protected `.keynest` export and
  authenticated restore; Recently deleted (30 days by default).
- **Custody.** AES-256-GCM Seal envelopes. With the keyring on (the default),
  each owner has a data key wrapped by a master key in the state directory.
  Labels, URLs, usernames, item rules, and full policy IDs are sealed with
  the secret. Kinds, recovery-code counts, item links, and dates stay plain.
- **Accounts.** First-owner bootstrap from a one-time log token; later
  accounts need SMTP and verified email. Optional TOTP second factor, recovery
  codes, and passkeys. Production Manager Web uses cookie sessions; local
  `ng serve` still uses a bearer against `http://localhost:8080/api/v1`.
- **Libraries.** `keynest-policy`, `keynest-generate`, and `keynest-seal`
  (`dev.keynest` 0.2.0). Seal v1 key-ID headers are not authenticated; Seal v2
  APIs are provisional until first publication.

## System design

Manager is a modular monolith. The three libraries are the only cryptographic
and policy surface; the API dogfoods their public types. Authorization,
ownership, and policy validity are server-side decisions. Model output never
grants permission.

```mermaid
flowchart TB
  subgraph clients [Clients]
    WEB["Manager Web<br/>Angular 22 · localhost:4200"]
    COMP["Browser companion<br/>MV3 · optional"]
    HTTP["HTTP / scripts<br/>Bearer /api/v1"]
  end

  subgraph api [Manager API · Spring Boot 4 · :8080]
    AUTH["Auth · sessions · TOTP · passkeys"]
    VAULT["Vault · health · export · restore"]
    TOOLS["Password tools"]
    AI["BYOK policy explain<br/>off by default"]
  end

  subgraph libs [Independent libraries]
    POL["keynest-policy"]
    GEN["keynest-generate"]
    SEAL["keynest-seal<br/>AES-256-GCM · Argon2id"]
  end

  subgraph store [Persistence]
    PG["PostgreSQL 16<br/>Flyway V1–V37"]
    STATE["State directory<br/>keyring + rollback anchor"]
  end

  COMP -->|"rules only, never field values"| WEB
  WEB -->|"dev: bearer to :8080"| AUTH
  WEB --> VAULT
  WEB --> TOOLS
  HTTP --> AUTH
  HTTP --> VAULT
  HTTP --> TOOLS
  AUTH --> POL
  VAULT --> SEAL
  VAULT --> POL
  VAULT --> PG
  VAULT --> STATE
  TOOLS --> GEN
  TOOLS --> POL
  TOOLS --> SEAL
  AI -.->|"ephemeral X-Keynest-AI-Key"| WEB
```

**Design choices that show up in the running system:**

- **Server-side open** ([ADR-0001](docs/architecture/decisions/ADR-0001-crypto-model.md),
  [ADR-0037](docs/architecture/decisions/ADR-0037-zero-knowledge-study.md)).
  Reveal, health, export, and restore unwrap envelopes on the API. A
  compromised operator or process can read secrets.
- **Keyring on by default** ([ADR-0026](docs/architecture/decisions/ADR-0026-keyring-and-rotation.md)).
  New installs create a master key in the state volume. Losing that volume
  without a keyring backup loses every item. Multi-instance is supported only
  with the keyring **off**.
- **Rollback anchor** ([ADR-0025](docs/architecture/decisions/ADR-0025-vault-rollback-detection.md))
  is on whenever the keyring is on. It refuses reads that disagree with the
  per-user log in the state directory.
- **Sealed item details** ([ADR-0035](docs/architecture/decisions/ADR-0035-metadata-sealing.md)).
  Search and sort open details in memory on the server. `KEYNEST_VAULT_METADATA`
  defaults to `sealed`.
- **Local Compose is a demo.**
  [`deploy/docker-compose.yml`](deploy/docker-compose.yml) uses public database
  credentials, the documented demo vault key, and loopback ports 8080/5432.
  Use synthetic data. Production rejects that demo key.
- **AI and agents are not the product yet.** `KEYNEST_AI_ENABLED` defaults to
  `false`. Policy help is built
  ([ADR-0039](docs/architecture/decisions/ADR-0039-policy-help.md)): a
  **Check impact** count that uses no AI, and rules suggested from a site's
  text behind its own switch, `KEYNEST_AI_RULES_SUGGEST_ENABLED` (default
  `false`), whose success test passed narrowly on accuracy (16 of
  20). When a website refuses a password, an AI provider can read its error to
  fill in the form that corrects the rules
  ([ADR-0046](docs/architecture/decisions/ADR-0046-fix-refused-rules.md)),
  behind `KEYNEST_AI_RULES_ERROR_ENABLED` (default `false`) and not yet tested
  with a real one; the form itself uses no AI. The breach helper
  ([ADR-0045](docs/architecture/decisions/ADR-0045-breach-helper.md)) finds the
  logins a breach affects without AI; an AI provider can read the company's
  email behind `KEYNEST_AI_BREACH_HELPER_ENABLED` (default `false`), not yet
  tested with a real one. Read-only MCP tools for AI agents
  ([ADR-0044](docs/architecture/decisions/ADR-0044-read-only-agent-tools.md))
  are off by default and no real agent has tried them yet.
  [`keynest run`](docs/manager/keynest-run.md) gives a script or CI job chosen
  Vault secrets; `KEYNEST_RUN_TOKENS_ENABLED` defaults to `false`.

Accepted decisions: [architecture index](docs/architecture/README.md).
Threat register: [threat model](docs/security/threat-model.md).

## Tech stack

Verified from the root [`pom.xml`](pom.xml),
[`apps/manager-api/pom.xml`](apps/manager-api/pom.xml),
[`apps/manager-web/package.json`](apps/manager-web/package.json),
[`apps/browser-companion/package.json`](apps/browser-companion/package.json),
[`deploy/docker-compose.yml`](deploy/docker-compose.yml), and
[`deploy/Dockerfile.api`](deploy/Dockerfile.api).

| Layer | Technology |
| --- | --- |
| Libraries | Java 21 (`maven.compiler.release=21`), Maven 3.9+ (image build: Maven 3.9.9 / Temurin 21). Artifacts `keynest-policy`, `keynest-generate`, `keynest-seal` at `0.2.0` |
| Manager API | Spring Boot **4.0.10**, Spring Web MVC, Spring Security, Spring Data JPA, Spring Boot Actuator (health only), Flyway, embedded Tomcat **11.0.29** |
| Crypto | AES-256-GCM via `javax.crypto`; Argon2id via `argon2-jvm` **2.11**; WebAuthn via `webauthn4j-core` **0.31.8** |
| Policy JSON | Jackson Databind **2.21.8**, NetworkNT JSON Schema Validator **1.5.4** |
| Persistence | PostgreSQL **16** (`postgres:16-alpine`) in Compose; H2 **2.5.250** for the standalone loopback profile |
| Manager Web | Angular **22.3.2**, Angular Material / CDK **22.3.4**, TypeScript **~6.0**, RxJS **~7.8**, Zone.js **~0.15**, `qrcode-generator` **2.0.4** |
| Node | `^22.22.3` or `^24.15.0` or `>=26.0.0` |
| Browser companion | Manifest V3 TypeScript; Chrome/Edge **121+**, Firefox **128+**; Vite **8.3.8** / Vitest **4.1.12** for its tests |
| Deploy | `deploy/Dockerfile.api` (Temurin 21 JRE, UID 10001); Compose v2; optional static Web on Vercel |
| Quality | JUnit **5.11.4**, ArchUnit **1.5.1**, Testcontainers **2.0.5**, JaCoCo **0.8.16**, SpotBugs, Spotless, Vitest + Playwright in Chrome |

CI also runs the Java test suite on **JDK 25** while keeping `--release 21`
([ADR-0005](docs/architecture/decisions/ADR-0005-java-and-toolchain-policy.md)).

## Quick start

Prerequisites for Manager: Docker Engine with Compose v2, Node.js 22.22.3
or later (or 24.15 or later, or 26) with npm, and free ports **8080**, **5432**, and **4200**. The API image supplies Java and
Maven. The library example needs **JDK 21** and **Maven 3.9+** on the host.

Use synthetic data. Compose publishes a demo vault key and development database
credentials. For an existing database, read
[backup and migration](docs/operators/database-migrations.md) first.

<a id="quickstart"></a>
<a id="quickstart-manager"></a>

### Manager (Docker API + local Web)

From the repository root:

```sh
docker compose -p keynest-local -f deploy/docker-compose.yml up --build -d
curl --fail http://localhost:8080/actuator/health/readiness
```

Wait for `{"status":"UP"}`. Repeat the readiness check while the first Maven
image build finishes. In PowerShell, use `curl.exe`. Both published ports bind
to `127.0.0.1` only. The database lives in volume `keynest_pg`; the keyring
lives in `keynest_state`. Startup detail:
[local setup](docs/operators/local-setup.md).

A healthy tools probe (no sign-in) looks like:

```sh
curl --fail http://localhost:8080/api/v1/tools/health
```

On this demo stack the body includes `"status":"ok"`,
`"product":"keynest-manager-api"`, `"policyId":"keynest.default.v1"`, and
`"demoKey": true`. The `prod` profile refuses that demo key.

<a id="run-manager-ui"></a>

In a second terminal, from the same checkout:

```sh
cd apps/manager-web
npm ci
npm start
```

Open [http://localhost:4200](http://localhost:4200). Use **http://localhost:4200**,
not `127.0.0.1` — they are different CORS origins, and the API allowlist is
`http://localhost:4200`. **Generate a password** and **Check a password** work
without an account.

### Create the first owner

A fresh install writes `KEYNEST SETUP TOKEN: <token>` once to the API log. Open
[http://localhost:4200/setup](http://localhost:4200/setup), paste the token, and
choose an email plus a password of at least 15 characters. The page signs you
in. Without the Web app:

```sh
docker compose -p keynest-local -f deploy/docker-compose.yml logs manager-api | grep "KEYNEST SETUP TOKEN"
curl -X POST http://localhost:8080/api/v1/auth/bootstrap \
  -H "Content-Type: application/json" \
  -d '{"token":"<token from the log>","email":"you@example.com","password":"<your password>"}'
```

`201` means the owner exists. The token works **once**, for **60 minutes** after
that API process started
([first-owner bootstrap](docs/security/controls/first-owner-bootstrap.md)).
Later accounts need [SMTP and verified activation](docs/operators/account-activation.md).
To try signup without a mail server, run the H2 API with the development-only
`dev` profile, which writes verification links to the API log
([local setup](docs/operators/local-setup.md#try-signup-without-smtp-development-only)).

Then **Vault → Add Vault item**. Stop API and PostgreSQL while keeping volumes:

```sh
docker compose -p keynest-local -f deploy/docker-compose.yml down
```

Do not pass `--volumes` unless you intend to destroy the local database and
keyring.

### Java libraries

No Manager, PostgreSQL, or network:

```sh
mvn -B -pl libs/keynest-seal,libs/keynest-policy,libs/keynest-generate -am install -DskipTests
mvn -B -f examples/external-consumer/pom.xml verify
```

Expected stdout from the example (keys and plaintext are never printed):

```text
PASS: standalone generation, policy validation, seal/open, rewrap and context rejection
```

Commands and limits: [standalone consumer](examples/external-consumer/README.md).

## Usage

### Manager Web

| Flow | Where |
| --- | --- |
| Generate / check without an account | Homepage accordions; `/#generator`, `/#check` |
| First owner | `/setup` |
| Sign in | Shared dialog; with two-step on, a code, recovery code, or passkey after the password |
| Vault | Add, search, reveal, edit, rotate, delete (moves to Recently deleted), expiry |
| Password health | Overview → **Check my passwords** (`POST /api/v1/vault/health`; nothing stored) |
| Check a breach | Overview → link on the **Password health** card: which saved logins a breach affects; no AI needed |
| Backup | Export selected items (up to 500) as a passphrase-protected `.keynest` file; restore through review |
| Account | Password policy (default, length-and-blocklist, or custom), two-step sign-in, passkeys, recent activity |

User guide: [docs/manager/README.md](docs/manager/README.md).

### HTTP API

Base path `/api/v1`. Account and Vault calls use `Authorization: Bearer <token>`
unless browser cookie sessions are on. Full catalog:
[docs/api/README.md](docs/api/README.md).

| Method | Path | Notes |
| --- | --- | --- |
| `GET` | `/actuator/health/readiness` | Traffic probe; `{"status":"UP"}` |
| `GET` | `/api/v1/tools/health` | No auth; policy id and `demoKey` / `developmentTools` |
| `GET` / `POST` | `/api/v1/auth/bootstrap` | First-owner setup |
| `POST` | `/api/v1/auth/login` | Bearer session (browser pages are refused when browser sessions are on) |
| `GET` / `POST` | `/api/v1/vault/items` | List or create (`generate: true`, optional `kind`) |
| `POST` | `/api/v1/vault/items/{id}/reveal` | `Cache-Control: no-store` |
| `POST` | `/api/v1/vault/health` | On-demand health report |
| `POST` | `/api/v1/vault/item-rules/correct` | Adds a website's stated rules to an item's own rules; no AI, saves nothing |
| `POST` | `/api/v1/vault/breach-check` | Saved items at a breached company or site; no AI |
| `GET` | `/api/v1/vault/recently-deleted` | Recover or delete for good from here |
| `POST` | `/api/v1/vault/exports/download` | Authenticated `.keynest` file |
| `POST` | `/api/v1/ai/policy/explain` | Optional; needs `KEYNEST_AI_ENABLED` and `X-Keynest-AI-Key` |
| `POST` | `/api/v1/ai/rules/suggest` | Optional; needs both AI switches and `X-Keynest-AI-Key` |
| `POST` | `/api/v1/ai/rules/read-error` | Optional; needs `KEYNEST_AI_ENABLED` and `KEYNEST_AI_RULES_ERROR_ENABLED` |
| `POST` | `/api/v1/ai/breach/clean`, `/api/v1/ai/breach/read` | Optional; needs `KEYNEST_AI_ENABLED` and `KEYNEST_AI_BREACH_HELPER_ENABLED` |
| `POST` | `/api/v1/account/password-policy/preview` | Impact counts for draft account rules; saves nothing |

`POST /api/v1/auth/register` is retired (`410 REGISTRATION_REQUIRES_VERIFICATION`).

<a id="run-api"></a>

### Run the API without Docker

JDK 21 and Maven 3.9+. Stop Compose if it holds port 8080. From the repository
root:

```sh
mvn -pl apps/manager-api -am package -DskipTests
java -jar apps/manager-api/target/manager-api-0.2.0.jar
```

The default profile listens on `127.0.0.1:8080` with in-memory H2. Data is
lost when the process exits. Same Web commands as above. Equivalent root
scripts: `npm run start-api`, `npm run start-web`, `npm run start-container`.

On Windows, this stops at startup, because the keyring needs file permissions
that Windows doesn't have. Use Docker, or set `KEYNEST_KEYRING_ENABLED=false`
for a trial.

### Browser companion

Optional Manifest V3 extension
([`apps/browser-companion`](apps/browser-companion/README.md)). On a button
press it reads a page’s `passwordrules` / `minlength` / `maxlength` — never
typed values — and hands them to Manager Web. No network, no Keynest token.
Install by hand (Load unpacked / Load Temporary Add-on). There is no store
listing.

## Configuration

Local Compose already sets demo values. For a real host, use
[deployment](docs/operators/deployment.md) and a private env file. Do not
commit secrets.

| Variable | Default (Compose / app) | Role |
| --- | --- | --- |
| `KEYNEST_DB_*` | `keynest` / `keynest` / `keynest` | PostgreSQL host pieces (`docker` profile). Demo passwords are public |
| `KEYNEST_VAULT_KEY_HEX` / `KEYNEST_VAULT_KEY_ID` | documented demo hex / `vault-v1` | Imported into the keyring on first start; required if the keyring is off |
| `KEYNEST_ALLOW_DEMO_VAULT_KEY` | `true` in local Compose | Explicit local opt-in; `prod` still rejects the demo key |
| `KEYNEST_KEYRING_ENABLED` | `true` | Per-user data keys in the state directory |
| `KEYNEST_VAULT_METADATA` | `sealed` | Sealed item details; `plain` is rollback-only |
| `KEYNEST_VAULT_RECENTLY_DELETED_DAYS` | `30` | Retention in Recently deleted (1–90) |
| `KEYNEST_BOOTSTRAP_ENABLED` | `true` | First-owner log token |
| `KEYNEST_PUBLIC_TOOLS` | `on` | Who may call generate/validate/hash (`on`, `signed-in`, `off`) |
| `KEYNEST_BROWSER_SESSION_ENABLED` | `auto` | Cookie sessions when `KEYNEST_BROWSER_ORIGIN` is set |
| `KEYNEST_CORS_ALLOWED_ORIGINS` | `http://localhost:4200` | Exact browser origins, no trailing slash |
| `KEYNEST_AGENT_TOOLS_ENABLED` | `false` | AI agents an owner connects may read public password rules, never the Vault; needs browser sessions ([design](docs/architecture/decisions/ADR-0044-read-only-agent-tools.md)). The owner approves an agent at `/connect` in Manager Web ([guide](docs/operators/agent-tools.md)) |
| `KEYNEST_AGENT_RUNS_ENABLED` | `false` | Leave it off: [agent access you approve](docs/architecture/decisions/ADR-0047-agent-access-you-approve.md) is being built, and only its server side and the helper program exist: there is no page yet, and no agent can ask. Needs agent tools, passkeys and the next setting |
| `KEYNEST_AGENT_RUNS_UNREVIEWED` | empty | Must be exactly `made-up-logins-only` to turn the setting above on, until a person outside the project has reviewed it |
| `KEYNEST_AI_ENABLED` | `false` | Optional BYOK policy explanation |
| `KEYNEST_AI_RULES_SUGGEST_ENABLED` | `false` | Rules suggested from pasted text; also needs `KEYNEST_AI_ENABLED` |
| `KEYNEST_AI_RULES_ERROR_ENABLED` | `false` | Let an AI provider read the error of a website that refused a password; also needs `KEYNEST_AI_ENABLED` ([guide](docs/api/policy-help.md#read-a-websites-error)) |
| `KEYNEST_AI_BREACH_HELPER_ENABLED` | `false` | Let an AI provider read a pasted breach email, with private details taken out; also needs `KEYNEST_AI_ENABLED` ([guide](docs/api/breach-helper.md)) |
| `KEYNEST_AI_SAVED_KEYS_ENABLED` | `false` | Owners with two-step sign-in may save their AI key, sealed; also needs `KEYNEST_AI_ENABLED` and browser sessions ([guide](docs/operators/saved-ai-keys.md)) |
| `KEYNEST_RUN_TOKENS_ENABLED` | `false` | Owners may make run tokens, each of which reads a few chosen Vault secrets for at most 90 days ([ADR-0043](docs/architecture/decisions/ADR-0043-keynest-run.md)); also needs browser sessions |
| `KEYNEST_AI_PROVIDERS` | none | Reviewed AI providers to offer, from `openai,anthropic,gemini,mistral,groq,openrouter,kimi,deepseek,xai,together,fireworks,cerebras,zai` ([guide](docs/api/policy-explanations.md#configuration-and-limits)) |
| `KEYNEST_AI_OPENAI_MODEL` | none | Another OpenAI model than the reviewed one; also turns OpenAI on |
| `KEYNEST_AI_GEMINI_MODEL` | none | Another pinned Google Gemini model than the reviewed one; also turns Gemini on |
| `KEYNEST_AI_ANTHROPIC_MODEL` | none | Another Anthropic model than the reviewed one; `KEYNEST_AI_PROVIDERS` must still name `anthropic` |
| `KEYNEST_AI_CUSTOM_0_NAME`, `…_URL`, `…_MODEL`, `…_NETWORK`, `…_KEY` (and `_1_` to `_4_`) | none | Up to five AI servers of your own ([guide](docs/operators/ai-own-server.md)) |
| `KEYNEST_AI_MISTRAL_MODEL`, `KEYNEST_AI_GROQ_MODEL`, `KEYNEST_AI_OPENROUTER_MODEL`, `KEYNEST_AI_KIMI_MODEL`, `KEYNEST_AI_DEEPSEEK_MODEL`, `KEYNEST_AI_XAI_MODEL`, `KEYNEST_AI_TOGETHER_MODEL`, `KEYNEST_AI_FIREWORKS_MODEL`, `KEYNEST_AI_CEREBRAS_MODEL`, `KEYNEST_AI_ZAI_MODEL` | none | The same for these providers. `xai` is Grok |
| `KEYNEST_API_BASE_URL` | `/api/v1` in production Web builds | Web → API destination; local `ng serve` uses `http://localhost:8080/api/v1` |

Operator reference: [runtime](docs/operators/runtime.md),
[keyring](docs/operators/keyring.md),
[browser sessions](docs/operators/browser-sessions.md),
[verification mail](docs/operators/verification-mail.md),
[web deployment](docs/operators/web-deployment.md).

## Security model

Read [docs/security/overview.md](docs/security/overview.md) before using real
credentials. Short version for `main`:

| Topic | Current contract |
| --- | --- |
| Opening secrets | Server-side AES-256-GCM. Not zero knowledge, not an audit, not a compliance certification |
| Account passwords | Argon2id hashes in the database |
| Item secrets | Seal envelopes under per-user data keys (keyring on) or the environment vault key (keyring off) |
| Item details | Label, URL, username, item rules, full policy ID sealed ([metadata sealing](docs/operators/metadata-sealing.md)). Kind, counts, links, dates, and account emails stay plain |
| Sessions | Opaque token digests server-side. Production Web: HttpOnly cookie, 30-minute idle / 12-hour lifetime, reveal budget. Local `ng serve`: tab-scoped bearer |
| Recovery | `.keynest` file restores items into a signed-in account. Full-instance recovery needs PostgreSQL **and** the matching keyring / vault key |
| AI | Off by default. Provider keys are not vault keys. No raw vault password is sent to the built-in explainer |
| Reporting | Private [GitHub Security Advisories](https://github.com/JordyNicholas/Keynest/security/advisories) ([SECURITY.md](SECURITY.md)). Synthetic repros only |

## Project structure

| Path | Responsibility |
| --- | --- |
| [`libs/keynest-policy`](libs/keynest-policy/) | Schema-backed password rules, credential kinds, Password Rules language |
| [`libs/keynest-generate`](libs/keynest-generate/) | CSPRNG generation under those rules |
| [`libs/keynest-seal`](libs/keynest-seal/) | Versioned seal/open/rewrap and Argon2id |
| [`apps/manager-api`](apps/manager-api/) | Spring Boot Manager API |
| [`apps/manager-web`](apps/manager-web/) | Angular Manager UI |
| [`apps/browser-companion`](apps/browser-companion/) | Optional MV3 companion |
| [`apps/cli`](apps/cli/) | The `keynest` command: `keynest run`, and `keynest helper`, which is being built |
| [`deploy`](deploy/) | API image and Compose files |
| [`examples/external-consumer`](examples/external-consumer/) | Standalone library consumer (no Keynest parent) |
| [`docs`](docs/README.md) | Guides, ADRs, threat model, API reference |

## Development and testing

Contributor setup: [CONTRIBUTING.md](CONTRIBUTING.md). Agent instructions:
[AGENTS.md](AGENTS.md).

```sh
mvn -B test
```

That runs Java tests, including Manager’s PostgreSQL Testcontainers, so Docker
must be available. Library-only: the [consumer example](examples/external-consumer/README.md).
Web, from `apps/manager-web`:

```sh
npm ci
npm run test:ci
```

`npm run test:ci` needs a working headless Chrome (`CHROME_BIN` or Playwright’s
Chromium). Disposable Compose HTTP smoke:

```sh
export COMPOSE_PROJECT_NAME=keynest-ci-0-1
docker compose -f deploy/docker-compose.yml up --build -d
python3 scripts/compose-smoke.py --disposable
docker compose -f deploy/docker-compose.yml down --volumes --remove-orphans
```

The last command **destroys that project’s volumes**. CI also enforces
formatting, ArchUnit, JaCoCo floors, and SpotBugs
([quality gates](docs/contributing/quality/README.md)).

## Documentation

Index: [`docs/README.md`](docs/README.md).

| Document | What it is |
| --- | --- |
| [Manager user guide](docs/manager/README.md) | Vault, account, tools, backup |
| [Local setup](docs/operators/local-setup.md) | Docker/H2 rehearsal |
| [Deployment](docs/operators/deployment.md) | Hosted Compose, CORS, images |
| [HTTP API](docs/api/README.md) | Sessions, Vault, tools |
| [Java libraries](docs/libraries/README.md) | Public APIs and compatibility |
| [Security model](docs/security/overview.md) | Trust boundaries |
| [Threat model](docs/security/threat-model.md) | Residual risks |
| [Architecture decisions](docs/architecture/README.md) | Accepted ADRs |
| [Roadmap](docs/contributing/project/roadmap.md) | Scope and gates |
| [Changelog](CHANGELOG.md) | Unreleased work on `main` |
| [v0.2.0 notes](docs/releases/0.2.0.md) | What changed, upgrade and limits |

## Status and limitations

**v0.2.0** (January 2, 2027) is the latest release. This is an early
self-host product, not a consumer password-manager substitute and not a SaaS.

Known limits:

- Server-managed decrypt. A database dump plus a lost keyring/key cannot
  recover secrets. Kinds, dates, links, and account emails remain readable in
  the database.
- Source distribution only. No Maven Central, no signed binary, no hosted
  vault. GHCR image publish is an optional CI dispatch, not a default.
- Local Compose is demo-keyed and loopback-only.
- Passkeys in Safari are untested. Authenticator codes stay phishable unless
  the owner turns **Passkey required** on.
- New signup needs complete SMTP settings (or the `dev` log
  transport on loopback).
- Optional AI explanation is operator-gated; only Google Gemini has been tried
  with a real key. `keynest run` has had no independent security review, and its
  files aren't signed for Windows or macOS; the read-only agent tools haven't been
  tried with a real agent; the Agent Gateway is not implemented.
- OIDC/SSO, team sharing, password recovery, and external KMS are not in this
  cut.

## Contributing

See [CONTRIBUTING.md](CONTRIBUTING.md) for toolchain, tests, and PR rules.
Issues and focused PRs track work. Branch names `KN#<issue>-<slug>`. Merge
classes and review: [pull requests](docs/contributing/pull-requests.md).
Questions about using the product belong in issues; suspected vulnerabilities
belong in private advisories.

## License

[Apache-2.0](LICENSE). SPDX: `Apache-2.0`.
