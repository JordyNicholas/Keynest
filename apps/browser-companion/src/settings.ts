/**
 * The one Manager Web address the owner enters in the options (ADR-0032 §1). The extension asks for permission for that
 * address only, runs its hand-off script there only, and opens **Add a Vault item** under it.
 */

export type ManagerAddress = {
  /** The address as kept: origin and path, ending in `/`, for example `https://keynest.example/`. */
  base: string;
  /** `https://host[:port]`, compared exactly with the page that asks for a reading. */
  origin: string;
  /** Manager Web's add form. */
  addItemUrl: string;
  /**
   * The match pattern for the permission and the hand-off script. Match patterns carry no port in Firefox, so it covers
   * the host on any port; the script and the background check the exact origin before they hand anything over.
   */
  matchPattern: string;
};

export const SETTINGS_KEY = 'managerBase';

/** The Manager Web address from what the owner typed, or null when it is not one Keynest accepts. */
export function parseManagerAddress(raw: string): ManagerAddress | null {
  const text = raw.trim();
  if (!text || text.length > 2000) return null;
  let url: URL;
  try {
    url = new URL(text);
  } catch {
    return null;
  }
  const https = url.protocol === 'https:';
  const localhost = url.protocol === 'http:' && url.hostname === 'localhost';
  if (!https && !localhost) return null;
  if (url.username || url.password || url.search || url.hash) return null;
  if (!/^[a-z0-9.-]+$/.test(url.hostname)) return null;
  const path = url.pathname.endsWith('/') ? url.pathname : `${url.pathname}/`;
  const base = `${url.origin}${path}`;
  return {
    base,
    origin: url.origin,
    addItemUrl: `${base}vault/new`,
    matchPattern: `${url.protocol}//${url.hostname}/*`,
  };
}

/** Whether a tab's address is Manager Web's add form at this address (query and fragment ignored). */
export function isAddItemPage(tabUrl: string | undefined, address: ManagerAddress): boolean {
  if (!tabUrl) return false;
  let url: URL;
  try {
    url = new URL(tabUrl);
  } catch {
    return false;
  }
  return `${url.origin}${url.pathname}` === address.addItemUrl;
}
