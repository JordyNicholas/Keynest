# Verify an operator-controlled HTTPS ingress

Each actual deployment needs its own evidence. The first real-HTTPS run, a private
test deployment on December 9, 2026, is recorded on H1 #278. The opt-in checker in
[#333](https://github.com/JordyNicholas/Keynest/issues/333) compares selected responses
with the reviewed Web/API contract. Running its tests only verifies disposable
loopback fixtures; it does not verify your host or close H1.

## Prerequisites and invocation

Use Python 3.10 or later, a direct network route to your own endpoints, and the
trusted **production browser artifact from the candidate being deployed**. That
directory must contain `index.html` and its generated `web-security.json`; build
it using the supported [Web build wrapper](web-deployment.md). Development-server
output is outside this contract. The declared revision is an operator assertion,
not proof that a remote server or local artifact was built from that revision.

From the repository root, replace the example URLs, artifact directory and SHA:

```sh
python3 scripts/check_https_ingress.py --probe --web-url https://keynest-test.example.com/ --api-url https://keynest-api-test.example.com/api/v1 --web-build apps/manager-web/dist/manager-web/browser --revision YOUR_40_CHARACTER_COMMIT_SHA
```

Use `python` instead of `python3` if that is your Python launcher on Windows. No
shell-specific variable syntax is required. For a same-origin API, supply the
same Web origin followed by `/api/v1`; the local build must use that same-origin
destination. Subpath-hosted Web applications and custom API base paths are not
covered by this first checker.

For an installation using a private CA, add `--ca-file /private/path/ca.pem`.
Certificate and hostname verification remain enabled. There is no insecure-TLS
option. A normal run uses the platform/Python trust store.

HTTP redirect checks are optional and require explicit source URLs:

```sh
python3 scripts/check_https_ingress.py --probe --web-url https://keynest-test.example.com/ --api-url https://keynest-api-test.example.com/api/v1 --web-build apps/manager-web/dist/manager-web/browser --revision YOUR_40_CHARACTER_COMMIT_SHA --web-http-url http://keynest-test.example.com/ --api-http-url http://keynest-api-test.example.com/api/v1/tools/health
```

The redirect must name the exact corresponding HTTPS destination. It is inspected
without following it. If your operator-approved setup intentionally redirects to
another canonical hostname, use that hostname as the deployment target and review
the alternate-host routing separately; this tool does not follow a chain.

Only `--probe` opts into connections. Targets reject credentials, query strings,
fragments and unexpected paths before any connection. Proxy environment variables
are ignored; the tool never reads browser sessions or supplies Authorization,
cookies, API keys, passwords or request bodies. It makes one GET per selected
check, with no retries. Do not put secrets in its arguments. If the local `openssl`
is 3.5 or later, it also runs `openssl s_client` once per address, without a shell,
to read the key exchange group (below); nothing is sent over that connection.

## Checks and output

| Check | Expected response |
| --- | --- |
| `WEB_ROOT` | HTTPS `/`, HTTP 200, HTML matching the trusted local index byte-for-byte, one reviewed response CSP and the matching generated document meta policy before resources |
| `WEB_DEEP_LINK` | HTTPS `/vault` serves the same policy contract as the root, without requiring an authenticated API call |
| `API_HEALTH` | HTTPS `/api/v1/tools/health`, HTTP 200, JSON content type and exact API baseline headers |
| `API_UNAUTHENTICATED` | HTTPS `/api/v1/vault/items`, HTTP 401, JSON content type, no-store and exact API baseline headers |
| `AGENT_ISSUER` | Only with `--agent-tools`: `/.well-known/oauth-authorization-server` on the Web origin, HTTP 200, JSON content type, exact API baseline headers, and an `issuer` that is the Web origin. It fails with `CONTENT_TYPE` or `RESPONSE_POLICY` when the proxy doesn't pass that address to the API ([ADR-0044](../architecture/decisions/ADR-0044-read-only-agent-tools.md)) |
| `AGENT_RESOURCE` | Only with `--agent-tools`: `/api/v1/mcp/metadata` names the Web origin followed by `/api/v1/mcp` as its `resource` |
| `API_DEMO_SETTINGS` | HTTPS `/api/v1/tools/health` says `"demoKey": false` (no key marked as the public demo key is in the keyring, whatever its state, or the demo key is not `KEYNEST_VAULT_KEY_HEX` with the keyring off) and `"developmentTools": false` (the demo seal and open do not answer). It fails with `DEMO_KEY`, `DEVELOPMENT_TOOLS`, or `HEALTH_BODY` for an API older than these fields ([threat model T08](../security/threat-model.md)) |
| `WEB_POST_QUANTUM`, `API_POST_QUANTUM`, with `--require-post-quantum` | The address negotiates a hybrid post-quantum group. It fails with `CLASSICAL_GROUP`, or with the reason no group could be read (`OPENSSL_TOO_OLD`; `OPENSSL_MISSING`; `OPENSSL_UNSUPPORTED` for LibreSSL, BoringSSL or another library; `NO_GROUP`; `TRANSPORT`; `ERROR`). `API_POST_QUANTUM` runs only when the API has its own host or port |
| `WEB_HTTP_REDIRECT`, when requested | Supplied HTTP root returns one redirect Location matching the HTTPS Web root |
| `API_HTTP_REDIRECT`, when requested | Supplied HTTP health URL returns one redirect Location matching the HTTPS API health URL |

All the HTTPS response checks require exactly one `nosniff`, `no-referrer`, `DENY` and
positive `max-age` HSTS header. Duplicate baseline/CSP/HSTS headers fail. The Web
response CSP must be either the reviewed framing policy or the complete response
policy generated in the trusted local artifact. Meta policy placement/content and
the configured API destination must match. Root and deep-link HTML must match the
trusted local index byte-for-byte; proxy HTML rewriting/minification or injected
preview scripts are outside this first exact-artifact check. These are conservative,
exact-contract comparisons: an intentionally different delivery contract requires
review, not a bypass flag. The metadata parser is not a full HTML5/browser validator;
the trusted local artifact and real browser evidence remain prerequisites.

Exit code 0 means all requested checks passed; exit code 1 means a failure. Output
is one JSON object with a timestamp, declared candidate SHA and fixed check/result
categories. It also has `keyExchange`, one entry per address (`WEB`, and `API` when
it has its own host or port): `{"result": "REPORTED", "group": "X25519MLKEM768",
"postQuantum": true}`, or `{"result": "UNAVAILABLE", "category": "OPENSSL_TOO_OLD"}`
when the group could not be read. A group the checker does not know is reported as
`OTHER`. Without `--require-post-quantum` the key exchange never changes the result. Invalid arguments and unexpected exceptions are sanitized too. It
never prints remote URLs, header values, response bodies or raw exception text.
The report does not retain host identity: record the operator-controlled hostname,
artifact provenance and deployment identifier separately in your private evidence.

`--timeout` defaults to five seconds and accepts values above zero up to ten.
Web HTML is limited to 2 MiB; local policy metadata is limited to 64 KiB. Body reads
check an elapsed-time budget between socket reads. DNS resolution and an active
socket operation depend on platform timing, so this is not an absolute process
deadline. Compressed HTML is refused; requests explicitly ask for identity encoding.

## Interpret the evidence and retain the remaining gates

A pass establishes only the observed response contract at that time. It does not
run Angular, verify browser framing enforcement, test credentialed CORS/CSRF,
demonstrate cookie transport, prove authenticated proxy/error/download paths,
validate resolved client identity, certify every edge location, or prove artifact
or application identity. The health body is read only for its two demo fields. Those fields are public, like the rest of `/tools/health`: anyone who reaches the API can see whether it uses the demo key or answers the demo tools. Production profiles refuse both, so `true` shows only on a host that allows them on purpose, and it tells a visitor so; it is
not interpreted as proof of health, and a pass cannot show which key the API uses.
Keep the [real browser fixture](../security/controls/web-csp-verification.md) and
the operator's disposable-account walkthrough alongside this result.

HSTS syntax and a positive lifetime are checked; `includeSubDomains`, preload
eligibility and retention are **not approved by a pass**. Review all affected DNS
names and rollback consequences before widening HSTS. Browsers do not treat IP
addresses as HSTS hosts; literal-IP checks can exercise certificates/headers but
are not browser HSTS evidence. See [HTTPS/HSTS responsibilities](deployment.md#api-response-headers-and-https-ingress).

For each candidate, retain the source/run and trusted build provenance, private
deployment identity, UTC observation time, sanitized report, exact browser/OS and
manual outcomes. Keep #278 open until its remaining transport, deployment and
security-acceptance gates are met. #268 still tracks supplementary platform,
upgrade, cross-instance and post-commit lost-response evidence. #328 records the
historical intermittent CI observation and the maintainer's subsequent successful
manual walkthrough; a passing ingress check does not establish its cause.

The command changes no server configuration or data and needs no application
rollback. Reverting the checker and its CI test step removes this verification
aid; it does not alter existing Web/API headers, sessions, keys or release gates.
No public hosting, mail/provider traffic, publication or release is introduced.

## Test the checker locally

```sh
python3 -m unittest discover -s scripts/tests -p test_https_ingress.py
```

Tests need Node (to use the real Web policy builder) and OpenSSL (to create a fresh
temporary certificate/key). They bind only loopback, exercise certificate/name
rejection, header/CSP/cache failures, bounds, redirects and output sanitization,
then remove their temporary keys. CI runs these tests in the existing packaged
Compose job without changing its seven application check names or publishing.

## Post-quantum key exchange at the ingress

Keynest does not terminate TLS; your ingress does. Its key exchange decides whether recorded traffic could be decrypted later by a quantum computer ("harvest now, decrypt later", [threat model T22](../security/threat-model.md)). That traffic includes sign-in passwords and revealed secrets. Keynest's own stored-data cryptography (Argon2id, AES-256-GCM Seal envelopes, SHA-256 digests) is not affected; see [#415](https://github.com/JordyNicholas/Keynest/issues/415).

Offer the hybrid TLS 1.3 group `X25519MLKEM768`, which combines classical X25519 with ML-KEM-768, so an attacker must break both:

- **nginx, HAProxy and other OpenSSL-based proxies:** OpenSSL 3.5 and later enables `X25519MLKEM768` by default. Prefer 3.5.6 / 3.6.2 or later: with older 3.5/3.6 releases, a server group list written with the `DEFAULT` keyword can fail to negotiate it with clients that offer only X25519 first (CVE-2026-2673). What matters is the TLS library the proxy binary is linked against, not the `openssl` command on the host. Check it with `nginx -V`, or the equivalent for your proxy.
- **Managed ingress or CDN:** check the provider's post-quantum key-agreement support and whether it applies to the connection between the provider and your origin as well as to the browser leg.
- **Check what was negotiated:**
  - `openssl s_client -groups X25519MLKEM768 -tls1_3 -connect <host>:443` (OpenSSL 3.5 or later) should report `Negotiated TLS1.3 group: X25519MLKEM768`. Because only that group is offered, a handshake failure means the server does not offer it.
  - In Chrome or Edge, the developer tools' Security panel names the key exchange group.

Keep a classical group such as `X25519` enabled as a fallback for older clients. The ingress checker reports the group each address negotiated when the machine running it has OpenSSL 3.5 or later, offering the hybrid groups first and `X25519`, `secp256r1` and `secp384r1` after them, as a current browser does; add `--require-post-quantum` to make a classical group fail the run. The group shown is the one this client got: a CDN can answer each region or client differently.

The ingress covers the browser leg only. Keynest's own outbound TLS connections run on the Java 21 TLS stack, which has no hybrid group until [JEP 527](https://openjdk.org/jeps/527) is available. Those connections are to the AI provider, which receives the user's provider key; to SMTP, which receives SMTP credentials; and to a remote PostgreSQL over TLS. They remain exposed to later decryption (T22).

## Primary references
- [RFC 10024](https://www.rfc-editor.org/rfc/rfc10024.html): hybrid ECDHE-MLKEM key agreement for TLS 1.3 (`X25519MLKEM768`).
- [OpenSSL 3.5 release notes](https://openssl-library.org/news/openssl-3.5-notes): default key shares offer `X25519MLKEM768`.
- [Python urllib handlers and disabling ambient proxies](https://docs.python.org/3/library/urllib.request.html)
- [RFC 6797: HSTS syntax and processing](https://www.rfc-editor.org/rfc/rfc6797.html)
- [MDN: HSTS behavior and deployment considerations](https://developer.mozilla.org/en-US/docs/Web/HTTP/Reference/Headers/Strict-Transport-Security)
