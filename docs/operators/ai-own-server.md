# A model of your own

Keynest can send its four optional AI requests, the [policy explanation](../api/policy-explanations.md), the [rules suggestion](../api/policy-help.md#rules-suggestion), the [reading of a website's error](../api/policy-help.md#read-a-websites-error) and the [reading of a breach email](../api/breach-helper.md), to a model you run yourself, at home or on a server you rent ([ADR-0042](../architecture/decisions/ADR-0042-any-ai-provider.md) §4). You can add up to five servers. Users then choose one like any other provider.

**Only you can add one.** The addresses come from environment settings. No page, account or request can set or change one.

**Which servers fit.** Any that speaks the Chat Completions shape at `/chat/completions` and can answer with a JSON schema: Ollama, LM Studio, vLLM and llama.cpp's server. Only Ollama is part of Keynest's own checks.

## The quick way: Ollama beside Keynest

A second Compose file runs Keynest with [Ollama](https://ollama.com) beside it. You need Docker, several GB of disk for the model's server and the default model (1 GB), and 6 GB of memory for the model's container. From the repository folder:

```bash
docker compose -p keynest-local -f deploy/docker-compose.yml -f deploy/docker-compose.ollama.yml run --rm ollama-pull
docker compose -p keynest-local -f deploy/docker-compose.yml -f deploy/docker-compose.ollama.yml up --build -d
```

The first command downloads the model, once. After that the model's server runs on a Docker network with no route to the internet and no published port, so other computers can't reach it and it can't pass the text on to one. Programs on the same computer still can reach it. Keep Docker up to date, because older versions let such a network look up names outside.

| Setting | Default | Meaning |
| --- | --- | --- |
| `KEYNEST_OLLAMA_MODEL` | `qwen2.5:1.5b` | The model. Set it for both commands |
| `KEYNEST_OLLAMA_NAME` | `Local model` | What users see |
| `KEYNEST_AI_RULES_SUGGEST_ENABLED` | `false` | Whether users can ask for rules from a website's text. Read "Choosing a model" first |
| `KEYNEST_AI_RULES_ERROR_ENABLED` | `false` | Whether users can have the model read the error a website showed when it refused a password. Read "Choosing a model" first |
| `KEYNEST_OLLAMA_MEMORY` | `6g` | The most memory the model's container may use |
| `KEYNEST_OLLAMA_KEEP_ALIVE` | `30m` | How long the model stays loaded after a request |

This way doesn't offer reading breach emails, because nobody has tried that with a model yet. The local Compose file is a demo with public passwords ([local setup](local-setup.md)). For a real installation, use the same second file with your own.

**Choosing a model.** The default is small so that it runs on an ordinary computer, and its policy explanation passed Keynest's checks each time it was asked. It is not good enough to suggest rules from a website's text, so the quick way leaves that off. In the [success test](../design/ai/policy-help-success-test.md) of 20 texts, run on GitHub's computers on January 1, 2027, Keynest and the models worked together, but the models misread most texts: `qwen2.5:1.5b` got 2 and then 3 right, and `qwen2.5:7b`, run with 8 GB for its container, got 4. Google Gemini got 16. Reading the error of a website that refused a password is off too, for the same reason: errors are shorter, so a model may do better with them, but nobody has tried. Before you turn it on for users, run its [success test](../design/ai/fix-rules-success-test.md) of 20 errors with your model. The form it fills in works without AI. A much larger model may do better, and nobody has tried one yet. Every suggestion still goes through Keynest's own checks and waits for the user to apply it. Pick one that doesn't think before it answers: thinking uses up the 2,048 tokens and the minute that Keynest allows. Read the model's license before you use it.

## A server you already have

| Setting (`KEYNEST_AI_CUSTOM_0_…` to `KEYNEST_AI_CUSTOM_4_…`) | Meaning |
| --- | --- |
| `NAME` | What users see, 1 to 40 characters. Give each server its own |
| `URL` | Scheme, host, port and base path, such as `http://192.168.1.20:11434/v1`. Keynest adds `/chat/completions`. At most 300 characters, with no user name, query or `..` |
| `MODEL` | The model's name as that server knows it, such as `qwen2.5:7b` |
| `NETWORK` | `private` for this computer or a private network, or `public`. There is no default |
| `KEY` | `none`, or `user` when each user brings a key |

`KEYNEST_AI_ENABLED=true` is needed too, `KEYNEST_AI_RULES_SUGGEST_ENABLED=true` for the rules suggestion, `KEYNEST_AI_RULES_ERROR_ENABLED=true` for reading a website's error and `KEYNEST_AI_BREACH_HELPER_ENABLED=true` for breach emails. Nobody has tried the last two with a model yet. These servers don't go in `KEYNEST_AI_PROVIDERS`. For example:

```bash
KEYNEST_AI_ENABLED=true
KEYNEST_AI_RULES_SUGGEST_ENABLED=true
KEYNEST_AI_CUSTOM_0_NAME="Home computer"
KEYNEST_AI_CUSTOM_0_URL=http://192.168.1.20:11434/v1
KEYNEST_AI_CUSTOM_0_MODEL=qwen2.5:7b
KEYNEST_AI_CUSTOM_0_NETWORK=private
KEYNEST_AI_CUSTOM_0_KEY=none
```

The Compose files don't forward these settings, except the one above for Ollama, so add them to your own configuration.

- **On this computer, with Keynest in Docker Desktop:** use the host `host.docker.internal`. Ollama and LM Studio listen only on the computer itself by default, and nobody has checked yet whether Docker Desktop on Windows reaches them that way. If it doesn't, the quick way above avoids the question.
- **On another computer at home:** that server has to listen on the network, for Ollama with `OLLAMA_HOST`. Anyone on the network can then use it, so allow only Keynest's computer in its firewall. If its name also leads to a public or link-local IPv6 address, Keynest refuses it, so write its private IPv4 address instead.
- **A rented server:** `NETWORK=public` needs `https` with a valid certificate and `KEY=user`.
- **Keynest in the cloud can't reach a computer at home.** That includes the [test deployment](test-deployment.md) on Render.

## What Keynest checks

**A wrong setting never stops Keynest.** That server isn't offered, and the log names the setting without its value, such as `KEYNEST_AI_CUSTOM_0_URL is missing or not allowed`. A second server with the same address and model isn't offered either.

**The address is checked before every request.** Keynest looks the name up and refuses if any address behind it is of the wrong kind:

| `NETWORK` | Allowed |
| --- | --- |
| `private` | This computer (`127.0.0.0/8`, `::1`) and private networks (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`, `100.64.0.0/10`, `fc00::/7`), with `http` or `https` |
| `public` | Ordinary public addresses, with `https` only |

Link-local addresses, where most clouds hand out a machine's own credentials, are always refused. So are the known ones of that kind elsewhere, and multicast, reserved and tunnel addresses.

- **With `http`,** the request goes to the address that was just checked. The server sees that address instead of its name.
- **With `https`,** the certificate must match the name before anything is sent. For a certificate from your own authority, add that authority to Java's trust store. No setting turns the check off.
- **A key never travels over plain `http`,** except to this same computer. A server elsewhere that needs a key needs `https`.
- **No redirects and no proxy,** and an answer of at most 32 KiB.

**Limit it on your network too.** Keynest checks the address, not what the server does. Let Keynest's host reach only the model server's address and port.

## What differs from other providers

- **Time.** A request may take 60 seconds in all instead of 15, because a computer at home can be slow to load a model. A reverse proxy in front of Keynest must wait longer than that, for example `proxy_read_timeout 75s` in nginx.
- **One at a time.** All your servers together get one request at a time, so that a slow one can't hold up the other providers. A second one is told to try again later.
- **No key needed.** With `KEY=none`, any signed-in user can use the server, within the [AI limits](../api/policy-explanations.md#configuration-and-limits). A request that carries a key is refused.
- **Saved keys.** With `KEY=user`, users can save a key ([guide](saved-ai-keys.md)). Keynest can't check it first. If you change the server's address or model, a saved key isn't used for the new one. Its owner sees "A server that is no longer offered" and can remove it. The same happens while you set `KEY=none`.
- **Changing a server.** After you put another server in the same place, ask users to reload Keynest. A page that was already open can still show the old name.
- **What users read.** Always "Not tried yet", that you set the server up, whether it is on a private network or the public internet, and that Keynest can't see what it does with their text. They never see its address. With `KEY=user`, the ID that pages use for the server is made from its address and model, so a signed-in user who guesses both could confirm the guess.
- **Answers.** Servers differ in how well they keep to a schema, so Keynest sends the schema twice, in the request's own field and in the instructions. It repairs no answer: anything but the exact fields is refused, and the user is told that Keynest couldn't read it.

## A local server may not stay local

Ollama also offers models that run in [its own cloud](https://docs.ollama.com/cloud.md), under names that end in `:cloud` or `-cloud`. Keynest refuses such names. Also set [`OLLAMA_NO_CLOUD=1`](https://docs.ollama.com/faq.md) on Ollama itself, as the Compose file does. Keynest can't tell whether another server passes the text on.

## Turn it off

Remove the server's settings and restart. No database change is involved. Saved keys for it are no longer used, and Keynest deletes them after 90 days without use.

## How this is tested

A GitHub job runs the Compose setup above with `qwen2.5:1.5b`, checks that the model's server can't reach the internet, and asks for the explanation and the [20 test texts](../design/ai/policy-help-success-test.md). It fails if Keynest can't reach the model or accepts none of its answers. The score is printed, not required.
