import { BRIDGE_ID, ensureBridge, savedAddress } from './bridge.js';
import { SETTINGS_KEY, parseManagerAddress } from './settings.js';

const form = document.getElementById('settings') as HTMLFormElement;
const input = document.getElementById('manager-address') as HTMLInputElement;
const status = document.getElementById('status') as HTMLParagraphElement;

void savedAddress().then((address) => {
  if (address) input.value = address.base;
});

form.addEventListener('submit', (event) => {
  event.preventDefault();
  const address = parseManagerAddress(input.value);
  if (!address) {
    status.textContent = 'Enter the https address where you open Keynest Manager Web, for example https://keynest.example.com/.';
    return;
  }
  // Firefox grants a permission only from the click itself, so the request comes before anything else waits.
  chrome.permissions
    .request({ origins: [address.matchPattern] })
    .then(async (granted) => {
      if (!granted) {
        status.textContent = 'Keynest needs permission for this address to hand rules to Manager Web. Nothing was saved.';
        return;
      }
      const previous = await savedAddress();
      await chrome.storage.local.set({ [SETTINGS_KEY]: address.base });
      if (previous && previous.matchPattern !== address.matchPattern) {
        await chrome.scripting.unregisterContentScripts({ ids: [BRIDGE_ID] }).catch(() => undefined);
        await chrome.permissions.remove({ origins: [previous.matchPattern] }).catch(() => false);
      }
      await ensureBridge(address);
      input.value = address.base;
      status.textContent = `Saved. The companion hands rules to ${address.base} and to no other address.`;
    })
    .catch(() => {
      status.textContent = 'Keynest could not save the address. Try again.';
    });
});
