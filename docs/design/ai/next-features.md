# Which AI features to add next

**Status:** proposed, December 31, 2026. A ranked list for the owner to choose from. Nothing here is approved or built, and each feature needs its own ADR and the owner's yes.

It follows the [AI plan](../../architecture/decisions/ADR-0038-ai-plan.md) and draws on the [idea catalog](../ideas/CATALOG.md), whose intake is closed: features 1 and 2 are new, the rest come from it.

## How they were ranked

1. Does it solve a moment when someone is stuck today?
2. Does it still help with AI switched off?
3. How little text leaves the server, and what is the worst a wrong answer can do?
4. How much of it is already built?

The limits accepted with the plan hold for all of them: no item names, addresses or usernames from the Vault go to an AI provider, no secret ever does, the person decides, and the companion fills nothing. Each works with any provider the user picks ([ADR-0042](../../architecture/decisions/ADR-0042-any-ai-provider.md)).

## The list

| | Feature | What it does for you | What leaves the server | Depends on |
| --- | --- | --- | --- | --- |
| 1 | **Breach helper** | Paste a "we were breached" notice. Keynest shows which of your logins it affects and what to change | The pasted notice, with email addresses hidden first | The health report and change-password links, both built |
| 2 | **Fix refused rules** | A site refuses a password. Paste its error and Keynest corrects that site's rules | The error text and the site's current rules | The rules suggestion, built |
| 3 | **Agent access you approve** | An AI agent asks for one login for one task, you approve it, and the agent never sees the password | Nothing from the Vault to the agent's model | `keynest run`, then [ADR-0044](../../architecture/decisions/ADR-0044-read-only-agent-tools.md), then its own ADR |
| 4 | **Rules from the page** | The companion picks up the rules a page states in words, so you don't copy them | The sentences you confirm | The companion and the rules suggestion, both built |
| 5 | **Rules from a written standard** | Paste a company password standard and get account rules to review | The pasted text | The rules suggestion and the impact preview, both built |

**Build first: the breach helper.** It is the only one that helps everyone who gets such an email, most of it works without AI, and nearly every part exists.

### 1. Breach helper

- **The stuck moment.** A notice arrives. Which login is it, was the password changed since, and where else is it used?
- **Without AI:** type the site and the date. Keynest finds the logins there, says whether each password was changed since that date, lists the other logins that share it, and links to the site's change-password page.
- **With AI:** paste the notice instead. The model fills fixed fields: the sites named, the date, and which kinds of data were exposed. The person checks them, and Keynest does the rest by itself. The model never learns what is in the Vault.
- **If the answer is wrong,** the person sees it before the search, and the worst result is a password changed for nothing.
- **Fake notices are common.** Keynest uses only its own change-password links, never one from the notice, and says so.
- **To settle in its ADR:** it adds a second pasted-text field to what [ADR-0019](../../architecture/decisions/ADR-0019-ai-egress-boundaries.md) allows. A notice usually holds the person's own email address, and often a username, so the text is checked against the saved usernames on Keynest's server and hidden before anything goes to a provider. It also names a company the person has an account with. That comes from the person's paste, not from the Vault, as with rule text today. It needs its own success test.
- **Not checked:** whether another password manager does this from a pasted notice. Others warn about known breaches from a shared list, which Keynest has only as an idea (roadmap C9).

### 2. Fix refused rules

The site's own error is the best description of a rule its page never mentioned. The model gets the error and the current rules and returns the same fixed fields as today. The same two parsers check them, and the person sees what changed before using it. It is the smallest feature here. It needs new test texts, because the current 20 have no error messages.

### 3. Agent access you approve

This has the most value of all, and the most risk, so it comes in the plan's order. `keynest run` puts a login into a program and not into the model. ADR-0044 adds the agent's identity, the approval and the record, and gives agents only public rules. The step after that joins the two. An independent security review comes before any of it is on by default.

### 4. Rules from the page

This is what the companion was first imagined for. Today it reads only rules declared in the page's code, which few sites have. Reading the page's text widens what the extension may read, so it needs a change to [ADR-0032](../../architecture/decisions/ADR-0032-browser-companion.md). It ranks below feature 2 because the extension must still be installed by hand.

### 5. Rules from a written standard

Useful to a small team adopting Keynest, and rare for one person. [ADR-0039](../../architecture/decisions/ADR-0039-policy-help.md) left it out on purpose until the item field had proved itself.

## Ideas that need a new decision first

Each breaks a limit the owner accepted, so it is named here and not designed.

| Idea | The limit it breaks |
| --- | --- |
| Asking questions about the Vault, search by meaning, or tidying names and duplicates | Item names, addresses or usernames would go to a provider. With a model on the owner's own server they wouldn't leave the network, but the rule makes no exception for that |
| Telling an agent how many logins are weak or reused (IDEA-016) | Vault counts would go to the agent's model |
| The companion filling a login that the owner approved for an agent | The companion fills nothing |

## Not worth adding

- **A paragraph that explains the health report** (IDEA-003). The report already sorts what to fix first, and IDEA-R06 rejects AI that only rewords.
- **An AI that approves, relaxes or applies anything** (IDEA-R02).
- **Reading screenshots of rules.** It sends far more than the rules, and pasting works.
