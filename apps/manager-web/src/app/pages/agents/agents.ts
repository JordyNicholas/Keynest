import { InjectionToken } from '@angular/core';

/** ADR-0044: what the approval page and **Account → Connected agents** share. */

/** Longest query the API reads; a longer one is never sent. */
export const MAX_AGENT_QUERY = 4096;
/** The most live connections and the most hand-added agents the API allows per owner. */
export const MAX_AGENTS = 10;

/** The page's own address: its query, and the way to leave for the agent. A test gives its own. */
export const PAGE_ADDRESS = new InjectionToken<Pick<Location, 'search' | 'replace'>>('PAGE_ADDRESS',
  { providedIn: 'root', factory: () => window.location });

/** One connection as the server lists it. */
export type AgentConnection = { id: string; name: string; approvedAt: string; expiresAt: string; waiting: boolean;
  lastUsedOn: string | null; endedAt: string | null; endReason: string | null };

/** One agent the owner added by hand. */
export type AddedAgent = { id: string; clientId: string; name: string; returnAddress: string };

const isText = (value: unknown): value is string => typeof value === 'string' && value.length > 0;
const optionalText = (value: unknown) => (isText(value) ? value : null);

/** Keeps only well-formed rows, so nothing odd reaches a label. */
export function connectionList(value: unknown): AgentConnection[] {
  return !Array.isArray(value) ? [] : value.filter((row) => isText(row?.id) && isText(row.name) && isText(row.approvedAt)
    && isText(row.expiresAt)).map((row) => ({ id: row.id, name: row.name, approvedAt: row.approvedAt,
      expiresAt: row.expiresAt, waiting: row.waiting === true, lastUsedOn: optionalText(row.lastUsedOn),
      endedAt: optionalText(row.endedAt), endReason: optionalText(row.endReason) }));
}

export function addedList(value: unknown): AddedAgent[] {
  return !Array.isArray(value) ? [] : value.filter((row) => isText(row?.id) && isText(row.clientId) && isText(row.name)
    && isText(row.returnAddress)).map(({ id, clientId, name, returnAddress }) => ({ id, clientId, name, returnAddress }));
}

/**
 * The address to leave for, or null when it isn't one an agent can have: `https`, or `http` on this computer. The API
 * builds and checks every such address; this only stops a broken or changed answer from sending the browser elsewhere.
 */
export function returnTarget(value: unknown): string | null {
  if (typeof value !== 'string') return null;
  let url: URL;
  try { url = new URL(value); } catch { return null; }
  if (url.username || url.password) return null;
  const local = url.protocol === 'http:' && ['localhost', '127.0.0.1', '[::1]'].includes(url.hostname);
  return url.protocol === 'https:' || local ? url.href : null;
}

/** Why a connection ended, in the server's fixed words. */
export function endedBecause(reason: string | null): string {
  switch (reason) {
    case 'DISCONNECTED': return 'You disconnected it';
    case 'SIGNED_OUT': return 'The agent signed out';
    case 'EXPIRED': return 'It reached its end date';
    case 'NEVER_USED': return 'The agent never finished connecting';
    case 'CODE_REUSED': return 'Its one-time code was used twice, so Keynest ended it';
    case 'OWNER_SIGNED_OUT': return 'Your password changed, or you signed out everywhere';
    case 'AGENT_REMOVED': return 'The agent was removed from this Keynest';
    case 'ADDRESS_CHANGED': return 'This Keynest moved to another address';
    case 'SWITCHED_OFF': return 'Agent connections were turned off';
  }
  return 'It ended';
}

/** A UTC day such as `2026-12-31` as the page writes it. Read as a time it could show the day before. */
export function utcDay(value: string | null): string {
  const date = value ? new Date(value) : null;
  return date && !Number.isNaN(date.getTime())
    ? date.toLocaleDateString(undefined, { year: 'numeric', month: 'long', day: 'numeric', timeZone: 'UTC' }) : '';
}
