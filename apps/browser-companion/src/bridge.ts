import { ManagerAddress, SETTINGS_KEY, parseManagerAddress } from './settings.js';

/** The hand-off script's registration: one script, on the Manager Web host only, in the top frame only. */
export const BRIDGE_ID = 'keynest-manager-bridge';

/** The Manager Web address the owner saved, or null. */
export async function savedAddress(): Promise<ManagerAddress | null> {
  const stored = (await chrome.storage.local.get(SETTINGS_KEY))[SETTINGS_KEY];
  return typeof stored === 'string' ? parseManagerAddress(stored) : null;
}

/**
 * Makes sure the hand-off script is registered for this address, and only for it. Returns false when the owner has
 * not granted the permission for the address, in which case no script is left registered.
 */
export async function ensureBridge(address: ManagerAddress): Promise<boolean> {
  const granted = await chrome.permissions.contains({ origins: [address.matchPattern] });
  const registered = await chrome.scripting.getRegisteredContentScripts({ ids: [BRIDGE_ID] });
  const current = registered[0];
  const matches = current?.matches?.length === 1 && current.matches[0] === address.matchPattern;
  if (current && (!granted || !matches)) await chrome.scripting.unregisterContentScripts({ ids: [BRIDGE_ID] });
  if (!granted) return false;
  if (!current || !matches) {
    await chrome.scripting.registerContentScripts([
      { id: BRIDGE_ID, matches: [address.matchPattern], js: ['manager-bridge.js'], runAt: 'document_start', allFrames: false },
    ]);
  }
  return true;
}
