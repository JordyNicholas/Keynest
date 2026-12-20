/**
 * The hand-off script on the owner's Manager Web address (ADR-0032 §3). It runs only there, in the top frame. When
 * Manager Web's add form announces that it is ready, it asks the background for the waiting reading and passes it to
 * the page with `window.postMessage`, to this page's own origin only. It reads nothing from the page.
 */
(() => {
  const READY = 'keynest-companion-ready';
  const VERSION = 1;
  let ready = false;

  function isReady(data: unknown): boolean {
    if (typeof data !== 'object' || data === null || Array.isArray(data)) return false;
    const keys = Object.keys(data);
    const message = data as { type?: unknown; version?: unknown };
    return keys.length === 2 && message.type === READY && message.version === VERSION;
  }

  function deliver(): void {
    chrome.runtime
      .sendMessage({ type: 'keynest-take-reading' })
      .then((reading) => {
        if (reading) window.postMessage(reading, location.origin);
      })
      .catch(() => undefined);
  }

  window.addEventListener('message', (event) => {
    if (event.source !== window || event.origin !== location.origin || !isReady(event.data)) return;
    ready = true;
    deliver();
  });

  // A press while the add form is already open: the form announced itself before the reading existed. The answer tells
  // the background whether this page can take it; if not, the background opens a new add form.
  chrome.runtime.onMessage.addListener((message, sender, sendResponse) => {
    if (sender.id !== chrome.runtime.id) return;
    if (typeof message !== 'object' || message === null || (message as { type?: unknown }).type !== 'keynest-reading-available') return;
    sendResponse(ready);
    if (ready) deliver();
  });
})();
