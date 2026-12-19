import { IconName } from '../../ui/icon.component';
import { BuiltInPolicy } from '../tools/built-in-policy';
import { VaultItem } from './vault-item';

export type ExpiryFilter = 'all' | 'attention' | 'expired' | 'soon' | 'upcoming' | 'later' | 'unset';
export type SearchField = 'all' | 'label' | 'url' | 'username';
export type VaultOrder = 'label' | 'expiry';
export type ExpiryCounts = { total: number; expired: number; soon: number; upcoming: number; later: number; unset: number };
/** `missingItems`: saved items the server's rollback record holds whose rows are gone (ADR-0025). */
export type VaultPage = {
  asOf: string; items: VaultItem[]; totalMatches: number; page: number; size: number; totalPages: number; counts: ExpiryCounts; missingItems?: number;
};
export type VaultSummary = Pick<VaultItem, 'id' | 'label' | 'url' | 'expiresAt' | 'createdAt' | 'updatedAt' | 'unavailable' | 'kind'>;
export type VaultOverview = {
  asOf: string; counts: ExpiryCounts; nextExpiry: VaultSummary | null; attention: VaultSummary[]; recent: VaultSummary[]; policy: BuiltInPolicy; missingItems?: number;
};

/** Shown for an item that differs from the server's rollback record (ADR-0025); its details are never sent. */
export const ITEM_UNAVAILABLE = 'This item doesn\'t match the vault\'s records, so Keynest won\'t show or change it. Ask whoever runs Keynest to check the vault.';

/** Shown for an item whose kind and saved rules disagree (ADR-0031 §2); its details are never sent. */
export const ITEM_KIND_MISMATCH = 'This item\'s kind doesn\'t match the rules it was saved under, so Keynest won\'t show or change it. You can delete it. Ask whoever runs Keynest to check the vault.';

/** The message for an unavailable item, by the reason the server gives. */
export function unavailableMessage(reason: string | null | undefined): string {
  return reason === 'kind_mismatch' ? ITEM_KIND_MISMATCH : ITEM_UNAVAILABLE;
}

/** Shown when saved items the server's rollback record holds are gone from the vault (ADR-0025). */
export function missingItemsMessage(count: number | undefined): string {
  if (!count) return '';
  const items = count === 1 ? '1 saved item is' : `${count} saved items are`;
  return `${items} missing from the vault and can't be shown. Ask whoever runs Keynest to check the vault.`;
}
export const expiryFilters: { id: ExpiryFilter; label: string; tone: 'neutral' | 'urgent' | 'warning' | 'healthy'; icon: IconName; count: (counts: ExpiryCounts) => number }[] = [
  { id: 'all', tone: 'neutral', icon: 'list', label: 'All items', count: counts => counts.total },
  { id: 'attention', tone: 'urgent', icon: 'alert', label: 'Need attention', count: counts => counts.expired + counts.soon },
  { id: 'expired', tone: 'urgent', icon: 'alert', label: 'Expired', count: counts => counts.expired },
  { id: 'soon', tone: 'urgent', icon: 'clock', label: 'Less than 14 days', count: counts => counts.soon },
  { id: 'upcoming', tone: 'warning', icon: 'clock', label: '14–29 days', count: counts => counts.upcoming },
  { id: 'later', tone: 'healthy', icon: 'check', label: '30+ days', count: counts => counts.later },
  { id: 'unset', tone: 'neutral', icon: 'minus', label: 'No expiry', count: counts => counts.unset },
];

/** Classification uses the exact remaining duration; rounded labels never decide buckets. */
export function expiryStatus(expiresAt: string | undefined, asOf: number) {
  const expiry = expiresAt ? Date.parse(expiresAt) : NaN;
  if (!Number.isFinite(expiry)) return { tone: 'neutral', label: 'No expiry' };
  const remaining = expiry - asOf;
  if (remaining <= 0) return { tone: 'urgent', label: 'Expired' };
  const day = 86_400_000;
  const tone = remaining >= 30 * day ? 'healthy' : remaining >= 14 * day ? 'warning' : 'urgent';
  const days = Math.floor(remaining / day);
  return { tone, label: days === 0 ? 'Less than a day left' : days === 1 ? '1 day left' : `${days} days left` };
}
