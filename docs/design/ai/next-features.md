# Which AI features to add next

**Status:** a ranked list from December 31, 2026. The owner chose feature 1, the breach helper, to build first (D45) and accepted the design of the agent tools that feature 3 depends on (D44). Feature 1 is built in [ADR-0045](../../architecture/decisions/ADR-0045-breach-helper.md). The owner accepted the design of feature 2, [ADR-0046](../../architecture/decisions/ADR-0046-fix-refused-rules.md) (D47); it is built, and its AI part is off and untested with a real provider. The design of feature 3, [ADR-0047](../../architecture/decisions/ADR-0047-agent-access-you-approve.md), is proposed and waits for the owner's decision. The rest is a proposal, and each feature needs its own ADR and the owner's yes.

It follows the [AI plan](../../architecture/decisions/ADR-0038-ai-plan.md) and draws on the [idea catalog](../ideas/CATALOG.md), whose intake is closed: features 1 and 2 are new, the rest come from it.

## How they were ranked

1. Does it solve a moment when someone is stuck today?
2. Does it still help with AI switched off?
3. How little text leaves the server, and what is the worst a wrong answer can do?
4. How much of it is already built?

The limits accepted with the plan hold for all of them: no names, addresses, usernames or secrets are taken from the Vault and sent to an AI provider, the person decides, and the companion fills nothing. Text that a person pastes can still hold something private. So the page always shows the exact text before it goes, and today's refusal of text that holds the form's password or username stays wherever there is such a form. Each works with any provider the user picks ([ADR-0042](../../architecture/decisions/ADR-0042-any-ai-provider.md)).

## The list

| | Feature | What it does for you | What leaves the server | Depends on |
| --- | --- | --- | --- | --- |
| 1 | **Breach helper** | Paste a "we were breached" notice. Keynest shows which of your logins it affects and what to change | The pasted notice, after links, email addresses, saved usernames and long numbers are taken out | The health report and change-password links, both built |
| 2 | **Fix refused rules** | A site refuses a password. Paste its error and Keynest corrects the rules it uses there | The error text only | The rules suggestion, built |
| 3 | **Agent access you approve** | An AI agent asks for one login for one task, you approve it, and the agent never sees the password | Nothing from the Vault to the agent's model | `keynest run`, then [ADR-0044](../../architecture/decisions/ADR-0044-read-only-agent-tools.md), then its own ADR |
| 4 | **Rules from the page** | The companion picks up the rules a page states in words, so you don't copy them | The sentences you confirm | The companion and the rules suggestion, both built |
| 5 | **Rules from a written standard** | Paste a company password standard and get account rules to review | The pasted text | The rules suggestion and the impact preview, both built |

**Build first: the breach helper.** It is the only one that helps everyone who gets such an email, most of it works without AI, and nearly every part exists.

**This changes the accepted order.** The plan (D37) goes from AI providers to `keynest run`, then agent tools, then agent access. The suggestion was to add features 1 and 2 beside the provider work, and leave the agent steps in their order. The owner was asked whether to build feature 1 first, ahead of the accepted order, and said yes (D45). The owner accepted feature 2's design the next day (D47).

### 1. Breach helper

Built. [ADR-0045](../../architecture/decisions/ADR-0045-breach-helper.md) settles the points below and says where it differs: company names are shown too, and a code or password is taken out instead of refusing the text.

- **The stuck moment.** A notice arrives. Which login is it, was the password changed since, and where else is it used?
- **Without AI:** type the site and the date. Keynest finds the logins there, says whether each password was changed since that date, lists the other logins that share it, and links to the site's change-password page.
- **With AI:** paste the notice instead. The model fills fixed fields: the sites named, the date, and which kinds of data were exposed. The person checks them, and Keynest does the rest by itself. The model never learns what is in the Vault.
- **If the answer is wrong,** the person can correct it before the search. The worst case is a missed site or a wrong date, which would make an exposed login look fine. So the result repeats the site and date it searched, and says "no login found for this site", never "you're safe".
- **Fake notices are common.** Keynest uses only its own change-password links, never one from the notice, and says so.
- **To settle in its ADR,** because each goes beyond what [ADR-0019](../../architecture/decisions/ADR-0019-ai-egress-boundaries.md) and [ADR-0039](../../architecture/decisions/ADR-0039-policy-help.md) allow today:
  - A second pasted-text field, and a longer one. Today's limit is 2,048 characters, and many notices are longer.
  - What is taken out. A notice can hold a reset link, a temporary password or a code, and usually has the person's name and email address. Keynest would remove links, email addresses, the owner's saved usernames and long numbers on its own server, and refuse text that seems to hold a code or password. That is a best effort, not a guarantee: a name or a postal address can remain. So the page shows the text that is left, and the person sends it or not. Today's rule is stricter: it refuses text that holds the form's password or username.
  - It names a company the person has an account with. That comes from the paste, not from the Vault, as with rule text today.
  - Showing the site the model named. Today no words from a model are ever shown. A site would appear only as a plain host name that also stands in the text as pasted, compared on Keynest's own server, or that the person typed. If the notice names a company but no site, the page says so and asks for the site.
  - Its own success test.
- **Not checked:** whether another password manager does this from a pasted notice. Others warn about known breaches from a shared list, which Keynest has only as an idea (roadmap C9).

### 2. Fix refused rules

Designed in [ADR-0046](../../architecture/decisions/ADR-0046-fix-refused-rules.md), accepted on January 1, 2027 (D47). It puts a form that needs no AI first, and uses AI only to fill that form in. Both are built. The AI part is off by default, and its [success test](fix-rules-success-test.md) with a real provider hasn't run yet.

The site's own error is the best description of a rule its page never mentioned. The model gets only the error and fills in the same fixed fields as today. Keynest then adds them to the site's current rules in code, runs the same two parsers, and shows what changed before anyone uses it. The current rules stay on the server, because they are saved with the item and [ADR-0039](../../architecture/decisions/ADR-0039-policy-help.md) lets nothing from the Vault go out.

It works for sites that aren't on the shared list, as the rules suggestion does today: for listed sites the list wins. It is the smallest feature here. It needs its own approval as a new use of pasted text, and new test texts, because the current 20 have no error messages.

### 3. Agent access you approve

Designed in [ADR-0047](../../architecture/decisions/ADR-0047-agent-access-you-approve.md), **proposed** on January 2, 2027, and not accepted yet. An agent asks for a command the owner wrote down beforehand, the owner approves one run with a passkey, and a small helper on the owner's computer runs it. The agent learns whether it worked and its exit code, never the output. An agent that runs in the owner's own account could still take the password if it turned hostile, and the design says so and describes a setup that prevents it, unless the command itself runs the agent's code or shows the password.

This has the most value of all, and the most risk, so it comes in the plan's order. `keynest run` puts a login into a program and not into the model. ADR-0044 adds the agent's identity, the approval and the record, and gives agents only public rules. The step after that joins the two. An independent security review comes before any real login is used with it.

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
