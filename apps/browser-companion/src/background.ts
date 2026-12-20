/**
 * The companion's background script (ADR-0032 §3). It does no work between presses: it wakes only when the hand-off
 * script on Manager Web asks for the waiting reading, and when the browser starts, to keep that script registered.
 * A classic script, because Firefox runs background scripts that way; it shares no code with the popup.
 */
(() => {
  const READING_KEY = 'reading';
  const SETTINGS_KEY = 'managerBase';
  const BRIDGE_ID = 'keynest-manager-bridge';
  const MAX_AGE_MS = 5 * 60 * 1000;

  type Saved = { origin: string; matchPattern: string };

  async function saved(): Promise<Saved | null> {
    const base = (await chrome.storage.local.get(SETTINGS_KEY))[SETTINGS_KEY];
    if (typeof base !== 'string') return null;
    try {
      const url = new URL(base);
      return { origin: url.origin, matchPattern: `${url.protocol}//${url.hostname}/*` };
    } catch {
      return null;
    }
  }

  function isTakeRequest(message: unknown): boolean {
    return typeof message === 'object' && message !== null && (message as { type?: unknown }).type === 'keynest-take-reading';
  }

  /** The waiting reading for the Manager Web page that asks, once, and only within 5 minutes of the press. */
  async function take(senderUrl: string): Promise<unknown> {
    const settings = await saved();
    if (!settings) return null;
    let origin: string;
    try {
      origin = new URL(senderUrl).origin;
    } catch {
      return null;
    }
    if (origin !== settings.origin) return null;
    const reading = (await chrome.storage.session.get(READING_KEY))[READING_KEY] as { readAt?: unknown } | undefined;
    await chrome.storage.session.remove(READING_KEY);
    if (!reading || typeof reading.readAt !== 'number' || Date.now() - reading.readAt > MAX_AGE_MS) return null;
    return reading;
  }

  chrome.runtime.onMessage.addListener((message, sender, sendResponse) => {
    if (sender.id !== chrome.runtime.id || !sender.tab || sender.frameId !== 0 || !sender.url || !isTakeRequest(message)) {
      return false;
    }
    take(sender.url).then(sendResponse, () => sendResponse(null));
    return true;
  });

  /** Firefox forgets registered scripts when it restarts, so registration is renewed at start-up. */
  async function keepBridge(): Promise<void> {
    const settings = await saved();
    const registered = await chrome.scripting.getRegisteredContentScripts({ ids: [BRIDGE_ID] });
    const granted = settings ? await chrome.permissions.contains({ origins: [settings.matchPattern] }) : false;
    const current = registered[0];
    const matches = !!settings && current?.matches?.length === 1 && current.matches[0] === settings.matchPattern;
    if (current && (!granted || !matches)) await chrome.scripting.unregisterContentScripts({ ids: [BRIDGE_ID] });
    if (settings && granted && (!current || !matches)) {
      await chrome.scripting.registerContentScripts([
        { id: BRIDGE_ID, matches: [settings.matchPattern], js: ['manager-bridge.js'], runAt: 'document_start', allFrames: false },
      ]);
    }
  }

  chrome.runtime.onStartup.addListener(() => void keepBridge().catch(() => undefined));
  chrome.runtime.onInstalled.addListener(() => void keepBridge().catch(() => undefined));
})();
