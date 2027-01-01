# ADR 0045 — Breach helper: which saved logins a breach affects

## Status

**Built; accepted by the owner's yes to merge its pull request, which records it. Whether the AI part helps is not tested yet** — December 31, 2026 (America/Sao_Paulo). The owner chose to build this feature first (owner decision D45, [roadmap §7](../../contributing/project/roadmap.md#7-honest-limitations-and-maintainer-decisions)), from [the ranked list](../../design/ai/next-features.md#1-breach-helper). This ADR records how it was built and the points that go beyond [ADR-0019](ADR-0019-ai-egress-boundaries.md) and [ADR-0039](ADR-0039-policy-help.md).

**Owner decision, December 31, 2026 (D45).** The third of three decisions in one message: "Build the breach helper first: you paste a 'we were breached' email and see which logins to change. The email goes to your AI provider, with links, email addresses, saved usernames and long numbers taken out. This puts it ahead of the order you accepted." The owner answered: "Yes to all three".

It amends [ADR-0010](ADR-0010-ephemeral-byok-policy-explanation.md) and [ADR-0019](ADR-0019-ai-egress-boundaries.md) for exactly one new kind of AI input and one new kind of answer, described in §4. There is no database migration.

## Context

A company writes that it was breached. The person then has to work out which login that is, whether the password was changed since, and where else the same password is used. Keynest knows all three, but the [health report](ADR-0028-vault-health-report.md) doesn't ask about one company or one date.

Such emails are long. They often hold the person's name, address, a case number, a phone number, sometimes a new password or a code. They are also the favourite costume of phishing. So two things matter more than how well a model reads: what goes to the provider, and that nothing in the email is ever trusted.

What exists and is reused: the read path, rollback anchor and limits of the health report, the change-password links ([ADR-0030](ADR-0030-policy-interoperability.md) §4), the AI providers with their keys, limits and transport ([ADR-0010](ADR-0010-ephemeral-byok-policy-explanation.md), [ADR-0041](ADR-0041-saved-ai-keys.md), [ADR-0042](ADR-0042-any-ai-provider.md)), and the fixed-fields answer of [ADR-0039 §7](ADR-0039-policy-help.md#7-the-second-try-d40-december-28-2026).

## Decision

### 1. Two parts, and the useful one needs no AI

**The search** takes a website or a company name and, if known, the last day of the breach. It runs on the Keynest server, uses no AI and is always there.

**Reading the email** is optional. It fills in the search form from a pasted email with the owner's AI provider. It never starts the search: the person checks the form and presses the button. It is off until the operator turns on both `KEYNEST_AI_ENABLED` and `KEYNEST_AI_BREACH_HELPER_ENABLED` (default `false`), so an upgrade sends nothing new.

Both are on one page, **Check a breach** (`/breach`), linked from the Password health card.

### 2. What the page says first

Fake breach emails are common, so the page opens with that, and says not to use a link or phone number from the email. Keynest shows no link, address or number from it. Every link on the page is Keynest's own.

### 3. What is taken out

`POST /api/v1/ai/breach/clean` takes the pasted text (at most 30,000 characters), takes private details out on the Keynest server and gives the rest back. No provider is called. Each detail becomes a placeholder:

| Placeholder | What it stands for |
| --- | --- |
| `[link]` | Any address with a scheme, `www.`, a path, a port or a query, also one that a line break cut in two, and long host names with more than three parts, which often carry tracking. A plain site name such as `acme.com` stays, because the email is about one |
| `[email]` | Email addresses, also with a space or a line break around the `@`, or hidden as "jo (at) acme.com" and "jo at acme dot com" |
| `[username]` | The owner's saved usernames, those in Recently deleted and the account's own address, and the part of a saved address before the `@` from four characters, unless it names a mailbox, such as `support`. A line break or another kind of dash or apostrophe doesn't hide one. A username of letters alone goes as a whole word, and from eight letters also inside one |
| `[number]` | Numbers with six digits or more, however they are grouped or broken over lines, the last digits of a card or identity number ("ending in 4242", "XXX-XX-5521"), and dates and years more than 15 years back, which may be a date of birth |
| `[code]` | What follows "password:", "code is" and the like, and words that look like a password or a code |
| `[name]` | The name in a greeting in English, Portuguese, Spanish, French, German or Italian, such as "Dear Sam" or "Prezado(a) Sam". "Dear Acme customer" stays |

Invisible characters, which could split an address in two, are removed first. Look-alike characters, HTML's codes such as `&#64;`, and "(at)" and "[dot]" become the characters they stand for. Common HTML tags and the `>` marks of a quoted email go.

The last two kinds, old dates and last digits go beyond what the owner was promised, because such emails hold them. The ranked list had said that text with a code or password would be refused. It is taken out instead: a refusal would leave the person to find it, and the text is shown before it goes either way.

**What can remain.** A name outside the greeting, a postal address, a five-digit postcode, a short or unusual code, a username Keynest doesn't know, a short one of letters alone stuck to other letters, and an email address spelled out as "jo at acme.com", which reads like "your account at acme.com", plain words left over from a link that a line break cut in two, a number of six digits or more that a line break splits right after a part that reads as a recent year, and a long number with words or signs between its parts that Keynest doesn't know. No rule finds all of these reliably. The page says so, shows the exact text in a box, and lets the person delete more.

**What can go too far.** Someone who uses a separate address for each company, such as `netflix@…`, loses that company's name from the text, because it is a part of their address. The form still takes it typed.

### 4. What is sent, and the amendment to ADR-0010 and ADR-0019

`POST /api/v1/ai/breach/read` takes `providerId`, `text` and the key, or `savedKey`. The server cleans the text again. **It goes to the provider only if that changes nothing.** So what leaves is exactly what the person saw, and a text that holds a link or a saved username never leaves, whatever the browser sent. When cleaning does change it, for example after an edit put a link back, nothing is sent, and the answer holds the text cleaned again.

| | Reading a breach email |
| --- | --- |
| Input to the provider | A fixed instruction, then the cleaned text in a delimited data block. Nothing else: no item, account or Vault data, and not that a saved username was found |
| What it reveals | That the owner has an account with this company, and whatever is left in the text. The page says both before the button |
| Output schema | `breach_notice`, `companies`, `sites`, `year`, `month`, `day`, and for passwords, payment details, identity numbers and contact details one of `exposed`, `not_exposed`, `not_said`. Every field required, no others |
| Authority | None. The answer fills a form that the owner checks; it changes nothing and starts no search |
| Bounds | 30,000 characters pasted, 12,000 sent; inbound body 96 KiB; the same key handling, timeouts, output limits, one more attempt and admission as the other AI routes, shared with them |
| Events and logs | A fixed `AI_BREACH_READ` event with `FOUND`, `NOT_USABLE` or the error code; cleaning records none. The text, the answer and the key are never logged or stored |

**Words from the model.** Until now no word a model chose reached a person. Here a company and a site can, under one rule: **it must stand in the text that was sent, as a whole word, and it is shown as the text writes it.** So the model can only point at words the person pasted. The ranked list foresaw this for sites. Company names are added, because many emails name no site. A name is at most 100 characters of letters, digits and a few signs. The year must stand in the text too. Keynest works out the last day itself: the end of the month or the year when no more is given, and never a future day. What was exposed comes back as fixed values that Keynest puts in its own words.

**Instructions inside the email.** The prompt says the text is data, but safety doesn't rest on that. The worst a hostile email can do is fill the form with another name from its own text or a wrong date, which the person sees before searching and which the result repeats.

### 5. The search

`POST /api/v1/vault/breach-check` takes up to five sites, up to five companies and a day, and lists the owner's items there.

- **How an item matches.** `SITE` when its address is the site, a part of it, or the site it is a part of, except on hosting places such as `github.io` where anyone can have a site. `NAME` when only the name is the same: the label or the address has the company's or the site's name in it. Keynest has no list of which domains belong together, so the page shows name matches apart and asks the person to judge. Items in Recently deleted aren't searched, and the page says so. Recovery codes and authenticator keys follow the login they belong to.
- **What to do with it.** `CHANGE`: not changed in Keynest since the breach. `CHANGED_SINCE`: changed after it. `ADDED_SINCE`: added after it, so Keynest can't tell how old the password is. `NO_DATE`: no date was given. The breach counts as going on until its last day has ended everywhere on earth, so a change on that same day doesn't count as safe.
- **The same password elsewhere.** The other items that hold the same secret are listed beside an item to change, found as in the health report, with a key made for that request.
- **Never "you're safe".** With no match, the page says that no saved item was found, what it searched for, and that this doesn't mean there is no account. Items it couldn't read are counted.
- **Limits.** It is read-only, opens passwords in memory as the health report does, shares that report's limit of one check at a time, needs no account password and answers no secret. It records `VAULT_BREACH_CHECK` with the outcome only. The names searched for are never logged or stored.

### 6. Offering it

The account rules answer gains `aiBreachHelper`, `true` when both switches are on and a provider is set up. The page then shows the AI part, with the provider's data notice and "Not tried yet" label of ADR-0042, and a line that says nobody has tested reading breach emails with a real key, or on a server like the operator's own. That line goes when the success test passes.

### 7. Tests

- The cleaner runs over [twelve made-up emails](../../design/ai/breach-helper-texts.json), in English and Portuguese, each with the strings that must go and the ones that must stay, and over hard inputs of the longest size with a time limit. Cleaning a cleaned text must change nothing.
- The read route refuses to send a text that isn't clean, with zero provider calls. Made-up answers try to bring in names and sites that aren't in the text, a future date, other fields and the key.
- Each provider adapter runs against a local stand-in, with the exact text in the request checked.
- The search runs on H2 and PostgreSQL: matches, dates, shared passwords, other owners' items, deleted and unreadable items.
- The log canary (T11) gains a pasted email, a company searched for, refused searches and a refused provider answer.

**Not tested: any real provider, and any real email.** The [success test](../../design/ai/breach-helper-success-test.md) says how to, and needs the owner's key.

## Consequences

- Anyone with a saved login can answer "does this breach affect me?" without AI.
- Keynest's AI input widens by one longer field of pasted text, which the server itself cleans and checks before it goes.
- A company or site name from the pasted text can now reach the page through a model's answer.
- A wrong match is possible both ways: a company whose site has another name is missed, and a namesake is listed. The page says so.
- Going back a release needs no step: the routes and the switch disappear, and nothing was stored.

## Alternatives not taken

- **Refuse a text that holds private details.** Almost every breach email holds some, so nobody could use it.
- **Send the text as pasted, with a warning.** The owner was promised that details are taken out.
- **Find the company without AI, by looking for saved sites in the text.** Worth adding later. It can't read the date or what was exposed, and it would point at every other company the email mentions.
- **Look the breach up in a public list.** That needs its own decision on what leaves the server (roadmap C9).
- **Change the passwords.** The person decides and does it.

## Threat model

Rows T16 and T24 are updated. **T16:** one more input and one more output for the optional AI part, as in §4. The cleaner reads saved usernames in memory and the search reads labels and addresses in memory, as the Vault list does; neither stores them. **T24:** a wrong or hostile date can make an exposed login look changed; the date is shown in the form and again in the result.
