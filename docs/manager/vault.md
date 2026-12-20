# Vault items and expiry

Open **Vault** to search, filter and manage your saved logins and other secrets. To find weak or shared passwords, use [Password health](#password-health) on the Overview.

## Add, edit, rotate, or delete

- **Add Vault item** saves an existing password or generates one using your account policy (other [kinds](#kinds-of-item) use their own rules). The label identifies the item. Username, website, and expiry are optional.
- Expand a card and choose **Reveal** to see its password for 15 seconds. **Conceal** hides it sooner. Closing the card, navigating away, or signing out clears the displayed value.
- **Older password than expected.** Each browser remembers the highest version of every item it has revealed (ADR-0025 §3). The version rises when the password changes or the server re-encrypts it. If a later reveal comes back with a lower version, or with none for an item this browser has seen, Keynest still shows the password but warns that the server's data may have been rolled back. The warning stays on the page until you dismiss it, and the next reveal of that item warns again. Don't rely on that password until whoever runs your Keynest server has checked it. If they confirm the older version is the right one, for example after they restored a backup, choose **I’ve checked, keep this version** and that browser stops warning about it. The browser keeps only item IDs and versions in its local storage, never labels or passwords. Clearing the site's data clears them, items never revealed in this browser are not covered, items not yet on item AAD v2 (Seal v1 items, and older items until the operator runs the Seal migration) carry no version and are not checked, and deleting an item here drops its entry.
- Use **Edit details** to change metadata. Use **Rotate** to save a replacement after changing the password at the external service.
- **Websites' own rules.** Some websites publish the password rules they accept, in a list shared by password managers, and Keynest carries a reviewed copy of it. When an item's website (an `https` address) is on that list, the add and rotate forms say so, list how the site's rules differ from your account rules, and generate and check the password with the site's rules, so the password works there. The site's rules can be weaker than yours when the site accepts no more; the form says when they are. A few sites allow fewer than 8 characters, which is shorter than Keynest generates: enter the password yourself for those. To use your own rules everywhere, clear **Use websites' own rules for their Vault items** under **Account settings → Password policy → Websites' own rules**. The switch applies from your next save; items already saved keep their password. See [site rules API](../api/vault-site-rules.md).
- **Change password on the site.** The rotate form, the open item and the Password health rows link to the page where the site lets you change your password: the page from the shared list, or the site's standard `/.well-known/change-password` address, which takes you to the change page on sites that support it. The link opens in a new tab; Keynest never opens it itself. Change the password there first, then save the new one with **Rotate**.
- **Expiry reminders for items under a site's rules** come only from the item's own expiry date, because the site list has no expiry. New items made in Manager Web get a 90-day date unless you change it.
- **Delete** requires confirmation. Use [Backup and restore](backup-and-restore.md) to keep portable copies of selected items.
- To delete several items at once, select them with the badge on each card, then choose **Delete selected** in the selection bar. Type the number of selected items and your account password to confirm. Up to 500 items can be deleted at once. All of them are deleted, or none: if any selected item was already deleted, nothing is deleted and the selection is cleared so you can select again. Deletion cannot be undone, so export the items first if you may need them. See the [batch delete API](../api/vault-batch-delete.md).

## Kinds of item

Besides website passwords, the Vault keeps four other kinds of secret ([ADR-0031](../architecture/decisions/ADR-0031-credential-kinds.md)). Choose the kind first in **Add Vault item**. It can't be changed later: to change it, add a new item and delete the old one.

| Kind | Holds | Rules |
| --- | --- | --- |
| Website password | A login, as every item was before | Your account rules, or the website's own rules where Keynest knows them |
| Backup passphrase | A passphrase for a backup, an encrypted disk or a password manager export | At least 20 characters, spaces allowed, no more than 4 identical characters in a row, not containing the item's username or your blocked strings, and never your Keynest account password. **Generate on save** makes 24 letters and digits |
| API token | A token or key a service issued | 8 to 1,024 printable ASCII characters, no spaces. Keynest doesn't generate tokens |
| Authenticator key | A website's setup key for an authenticator app (the secret behind its six-digit codes) | The key (16 or more letters A–Z and digits 2–7, spaces and hyphens ignored) or the `otpauth://totp/` link from the website |
| Recovery codes | A website's single-use recovery codes | One code per line, up to 50 codes, each 4 to 64 printable ASCII characters, no code twice |

- **Each kind uses its own rules**, never your account rules or a website's rules, because those describe website passwords. The form checks the secret as you save and says what to fix.
- **Keep second factors apart.** An authenticator key and recovery codes are always items of their own, never inside the login item. If both sat in one place, anyone who opened that item would have both steps of your sign-in. You can link them to their login with **For**, so the Vault shows them side by side; the link opens nothing and you can change or clear it with **Edit details**. Deleting the login clears the link.
- **No sign-in codes.** Keynest keeps an authenticator key so you can move it to a new phone. It never shows the current six-digit code, so the Vault doesn't become a second authenticator app.
- **Not your account password.** Keynest refuses a backup passphrase that is your Keynest account password. It compares the passphrase with the stored hash of your account password, so it limits how many such comparisons it makes in a short time: if you see a message asking you to wait, try again a minute later.
- **Recovery codes left.** The Vault card shows how many codes are left without opening the item. Reveal the list, then choose **Mark used** beside the code you just used: Keynest removes it and lowers the count. If the list changed since you revealed it, for example in another tab, nothing is removed and Keynest asks you to reveal it again. The last code can't be marked used; replace the list when the website gives you new codes.
- **Changing the secret.** **Rotate** works for website passwords and backup passphrases, and can generate a new passphrase. A token or an authenticator key uses **Replace**, and recovery codes use **Replace the list**. Change it where it is used first, then save it here.
- **Find items by kind** with the **Kind** filter beside the search. Each card shows the kind of anything that isn't a website password.
- **Expiry** works for every kind. It is most useful for API tokens: add the date the service gave the token and Keynest reminds you before it stops working.

## Password health

The **Password health** card on the **Overview** checks your saved passwords when you choose **Check my passwords**. Nothing is checked before you press it, and nothing about the result is saved: the server opens each item in memory, reports what it found and keeps no copy. To check again later, choose **Check again**.

The result lists:

- **Doesn't meet your current rules**: passwords that fail your account's password rules as they are now, with the reasons. Items of other [kinds](#kinds-of-item) are checked against their kind's rules, and the row says so. Each save already checks the rules, so this usually means you tightened your rules after saving the item. An item whose website has its own rules is checked against that site's rules, and the row says so. The card also says when the item was saved under different rules.
- **Used on more than one item**: groups of your items that share a password or secret. Only your own items are compared, and only website passwords, backup passphrases and API tokens.
- **Expired** and **Expires within 14 days**: the same groups as the Overview's expiry counts.
- **Not changed in over a year**: shown for information only and not counted as needing attention, because current guidance advises against changing passwords on a schedule.
- **Few recovery codes left**: recovery codes items with two or fewer codes left, counted as needing attention. Ask the website for new codes.
- **API tokens with no expiry date**: for information only. Add the date the service gives a token so Keynest can remind you.
- **Couldn't be checked**: items Keynest couldn't open, for example one that differs from the server's records (its name is hidden), one whose kind doesn't match the rules it was saved under, or one below a security floor your operator set. Such an item isn't listed under any other finding, even if its expiry date has passed. Ask whoever runs your Keynest server about it.

Each row links to that item's **Rotate** or **Replace** page, except API tokens with no expiry date, which link to **Edit details**, and **Couldn't be checked**, which has no link. The result stays only in the page's memory: leaving the Overview, refreshing, signing out or switching accounts clears it. Breach exposure is not checked, and the check never calls an AI model. If a check is already running for your account, wait a few seconds and try again. See the [health report API](../api/vault-health.md).

## Manager Web browsing

The Vault uses the [bounded search endpoint](../api/vault-browsing.md#search-page) for listing. Search is debounced 250ms and lives in memory/request bodies; changing the text, field, sort, expiry group, page or size closes expanded content, clears secrets/timers and cancels stale reads. The URL carries only the expiry group and optional item UUID (`/vault?expiry=upcoming&item=<uuid>`), so overview links can target a real filtered view. Clearing search retains the expiry filter. Whole-Vault expiry counts are labelled separately from matching results.

One Angular Material expansion panel opens at a time. Its header contains label/domain/expiry only; reveal, edit, rotate and confirmed delete are inside. Expansion itself never reveals a password. Collapsed content becomes inert. Explicit reveals remain POST/no-store and conceal after 15 seconds, with a visible countdown. Collapse/navigation/session changes cancel pending reveals and discard displayed values. Server-side completion cannot be undone merely by cancelling a browser subscription.

Loading, first-use, filtered-empty, selected-item-unavailable and persistent failure/retry states are distinct. Deletion refreshes counts and lets the server clamp the last page. The former duplicate upcoming-expiry list is replaced by explicit expiry filters; per-item notification lead time remains visible metadata, separate from the fixed overview buckets.

Manual Windows/Edge checks: browse each page size; combine label/URL/username queries with every expiry group; clear only search; follow/refresh a selected-item URL; navigate headers with keyboard and open one panel; reveal/collapse and wait for the countdown; change page/filter during a pending request; delete the last item on a page; verify 320px/enlarged-text reflow, action alignment, reduced motion, empty/failure recovery and logout concealment. Browser unit tests and a build do not replace that walkthrough.

## Validation follow-up: visual controls (#222)

Semantic expiry colors are shared with the overview: red for expired/less than 14 days and the aggregate attention group, amber for 14–29 days, green for 30+ days, and neutral for no expiry/all-items controls. Labels, counts, icons and aria-pressed selection remain present; color does not replace the meaning. The exact duration buckets and “expiry is not strength” explanation are unchanged.

The page footer combines a compact numbered paginator and the existing 10/25/30/50 size choices. It shows a bounded number window with ellipses/edge pages on wider containers and three nearby numbers with previous/next at mobile widths. The current number has aria-current, inaccessible directions are disabled, repeated current-page clicks do not request data, and successful page changes focus the results heading. No unbounded list of page buttons is generated.

Item actions use local decorative SVGs, shorter labels, consistent touch targets and a two-column compact/four-column wide layout, falling back to one column in especially narrow content. Delete has explicit text, a destructive color and its existing confirmation; reveal/conceal, editing and rotation keep their original behavior. Timed reveals retain their countdown and lifetime. No icon font or network icon service is required.

Focused browser tests exercise bounded pagination, current/disabled states, small-container reflow, page-result focus, labels and action layout/behavior. See [supplementary platform verification](https://github.com/JordyNicholas/Keynest/issues/268) for the Windows/Edge walkthrough.

## Vault expiry date entry

Users can type a numeric date or open the calendar and navigate months/years. Browser locale determines the initial Gregorian date order and display; the format control offers DD/MM/YYYY, MM/DD/YYYY or YYYY-MM-DD explicitly. The field shows its current pattern. Numeric slash, dot, dash and whitespace separators are accepted with that order; years require four digits. Invalid and incomplete dates are rejected without Date.parse normalization. Ambiguous numeric dates follow the chosen order, never an inferred fallback. Calendar month/day names use the browser locale; explicit order choices change the input format, not application language. No date-format preference is persisted.

A selected date expires at 23:59:59.999 in the browser's local timezone. The client sends its ISO UTC instant, so selection is not approximated as a number of 24-hour days. Default new-item selection is 90 local calendar days ahead. Clearing the create field creates an item without expiry. On edit/rotation, the current expiry is displayed and the calendar starts there; leaving the new-date field blank preserves the original instant. This avoids changing an existing expiry time during an unrelated metadata edit. Past choices and dates beyond the supported year range are invalid. Notification lead time remains a number of days before expiry.

## Additive API contract

POST/PUT Vault item bodies accept optional `expiresAt`, an ISO-8601 instant (an explicit numeric timezone offset is also accepted). The API rejects a past absolute expiry, an unsupported calendar range, or supplying both `expiresAt` and `expiresInDays` before saving changes. Owner checks remain unchanged. `expiresAt: null`/omission means no expiry on create and keep existing expiry on update; this does not add an expiry-clearing mutation for existing items.

Existing `expiresInDays` clients and Java request constructors retain their prior behavior, including relative-date fixtures for expired items. The database already stores an Instant; no schema, encryption, export-payload, reminder-processing or session migration is needed. The frontend routes for create/edit/rotation load lazily so the picker is not part of public landing-page startup.

### Verification and rollback

Tests cover locale/explicit formats, leap-day and rollover rejection, manual entry and Material calendar selection, local-day/ISO conversion, invalid-input save refusal, exact authenticated request payloads, preservation on metadata updates and existing relative API compatibility. API negatives cover conflicts, malformed/past/out-of-range dates and unchanged records after rejection. Run the normal Angular builds/tests, Maven matrix and packaged/hosted PostgreSQL smoke.

Before closing the human UI gate, check Windows/Edge manual entry and calendar navigation with pt-BR and en-US, focus/keyboard, reduced motion and narrow screens. Automated tests do not replace that walkthrough. Reverting the UI/API slice requires no data migration; already stored absolute expiry instants remain valid ordinary Vault metadata.

If you try to save a login already present with the same username, password and website, the form shows “This login is already saved in your Vault.” Other fields remain available to edit and the password input is cleared. A missing website matches another missing website; restore still supports its separately reviewed Keep both choice.
