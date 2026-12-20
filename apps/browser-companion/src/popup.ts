import { savedAddress, ensureBridge } from './bridge.js';
import { RawPage, ReadOutcome, buildReading, readPasswordFields } from './reading.js';
import { isAddItemPage } from './settings.js';

/** Storage key for the one waiting reading, in the extension's session storage (memory only). */
const READING_KEY = 'reading';

const status = document.getElementById('status') as HTMLParagraphElement;
const options = document.getElementById('open-options') as HTMLButtonElement;

function say(text: string, offerOptions = false): void {
  status.textContent = text;
  options.hidden = !offerOptions;
}

options.addEventListener('click', () => {
  void chrome.runtime.openOptionsPage();
  window.close();
});

function sentText(outcome: Extract<ReadOutcome, { ok: true }>): string {
  const host = new URL(outcome.reading.origin).host;
  const count = outcome.reading.fields.length;
  const parts = [
    `Read ${count === 1 ? 'one set' : `${count} sets`} of password rules from ${host}. Confirm them in Keynest on Add a Vault item.`,
  ];
  if (outcome.more) parts.push('The page has more than 10 password fields; Keynest read the first 10.');
  if (outcome.unusable) parts.push(`${outcome.unusable} field(s) declared rules Keynest cannot use, so they were left out.`);
  return parts.join(' ');
}

/** One press: read the pressed tab, keep the reading for 5 minutes at most, and hand it to Manager Web. */
async function press(): Promise<void> {
  const address = await savedAddress();
  if (!address) {
    say('Enter your Keynest Manager Web address in the options first.', true);
    return;
  }
  const [tab] = await chrome.tabs.query({ active: true, currentWindow: true });
  if (tab?.id === undefined) {
    say('Keynest could not find the page you are on.');
    return;
  }
  if (tab.url && new URL(tab.url).origin === address.origin) {
    say('This is Keynest itself. Open the website’s own sign-up or change-password page, then press the button there.');
    return;
  }
  let page: RawPage | undefined;
  try {
    const results = await chrome.scripting.executeScript({ target: { tabId: tab.id }, func: readPasswordFields });
    page = results[0]?.result;
  } catch {
    page = undefined;
  }
  if (!page) {
    say('Keynest cannot read this page. Browser pages and extension stores are closed to extensions.');
    return;
  }
  const outcome = buildReading(page, Date.now());
  if (!outcome.ok) {
    say(
      outcome.reason === 'not_https'
        ? 'Keynest reads rules only from https pages.'
        : outcome.unusable
          ? 'This page declares password rules Keynest cannot use, so nothing was sent.'
          : 'This page does not declare password rules. Keynest uses your account rules, or you can type the site’s rules on the item.',
    );
    return;
  }
  if (!(await ensureBridge(address))) {
    say('Keynest needs permission for your Manager Web address. Open the options and save the address again.', true);
    return;
  }
  await chrome.storage.session.set({ [READING_KEY]: outcome.reading });
  say(sentText(outcome));
  const open = (await chrome.tabs.query({ url: address.matchPattern })).find((candidate) => isAddItemPage(candidate.url, address));
  if (open?.id !== undefined) {
    await chrome.tabs.update(open.id, { active: true });
    await chrome.windows.update(open.windowId, { focused: true });
    await chrome.tabs.sendMessage(open.id, { type: 'keynest-reading-available' }, { frameId: 0 }).catch(() => undefined);
  } else {
    await chrome.tabs.create({ url: address.addItemUrl, active: true });
  }
}

press().catch(() => say('Something went wrong while reading this page. Press the button again.'));
