/** Capture before Angular routing; raw proof exists only in transient module/component memory. */
export type VerificationPurpose = 'NEW_ACCOUNT' | 'EXISTING_OWNER';
export type VerificationLink = { purpose: VerificationPurpose; token: string; capturedAt: number };
const listeners = new Set<() => void>();
let pending: VerificationLink | null = null;
let expiry: ReturnType<typeof setTimeout> | undefined;

export function captureVerificationFragment(location: Pick<Location, 'pathname' | 'search' | 'hash'> = window.location,
  history: Pick<History, 'replaceState'> = window.history): boolean {
  clearVerificationLink();
  const route = location.pathname === '/verify-email';
  const fragment = location.hash.startsWith('#') ? location.hash.slice(1) : location.hash;
  if (!route && fragment.length <= 256 && !new URLSearchParams(fragment).has('token') && !new URLSearchParams(fragment).has('purpose')) return true;
  try { history.replaceState(null, '', location.pathname + (route ? '' : location.search)); }
  catch { listeners.forEach(listener => listener());return false; }
  if (!route || location.search || !fragment || fragment.length > 256) { if (route) listeners.forEach(listener => listener());return true; }
  const fields = new URLSearchParams(fragment);
  const purpose = fields.get('purpose');const token = fields.get('token') ?? '';
  let count = 0;fields.forEach(() => count++);
  if (count !== 2 || fields.getAll('purpose').length !== 1 || fields.getAll('token').length !== 1
    || (purpose !== 'NEW_ACCOUNT' && purpose !== 'EXISTING_OWNER') || !/^[A-Za-z0-9_-]{43}$/.test(token)) { listeners.forEach(listener => listener());return true; }
  pending = { purpose, token, capturedAt: Date.now() };
  expiry = setTimeout(clearVerificationLink, 10 * 60 * 1000);
  listeners.forEach(listener => listener());
  return true;
}
export function takeVerificationLink(): VerificationLink | null {
  const result = pending;pending = null;
  if (expiry) clearTimeout(expiry);expiry = undefined;
  return result && Date.now() - result.capturedAt < 10 * 60 * 1000 ? result : null;
}
export function clearVerificationLink(): void {
  pending = null;if (expiry) clearTimeout(expiry);expiry = undefined;
}

export function onVerificationLink(listener: () => void): () => void {
  listeners.add(listener);return () => listeners.delete(listener);
}
/** Install before Angular's location listeners; same-document mail links must not enter router state. */
export function installVerificationFragmentCapture(): boolean {
  if (!captureVerificationFragment()) return false;
  const intercept = (event: Event) => {
    const fragment = window.location.hash.slice(1);
    if (!fragment || (window.location.pathname !== '/verify-email' && fragment.length <= 256
      && !new URLSearchParams(fragment).has('token') && !new URLSearchParams(fragment).has('purpose'))) return;
    event.stopImmediatePropagation();
    if (!captureVerificationFragment()) {
      clearVerificationLink();document.body.textContent = 'This verification link could not be cleared safely. Close this tab and open the link again.';
    }
  };
  window.addEventListener('popstate', intercept, true);
  window.addEventListener('hashchange', intercept, true);
  return true;
}
