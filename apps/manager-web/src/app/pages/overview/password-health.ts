/** ADR-0028: the Vault health report as the API returns it. Item IDs, labels, codes and dates only; never a password. */
/** changePasswordUrl: the site's change-password page (ADR-0030 §4), or null. Keynest never fetches it. */
export type HealthItemRef = { id: string; label: string; changePasswordUrl?: string | null };
export type HealthRuleFailure = HealthItemRef & {
  savedUnderPolicyId: string | null; violations: string[];
  /** ADR-0030 §3: the rules this item was checked against, which are a listed site's own rules where they apply. */
  checkedAgainstPolicyId?: string;
};
export type HealthDateFinding = HealthItemRef & { at: string };
export type HealthUnchecked = { id: string; label: string | null; reason: 'VAULT_ITEM_UNAVAILABLE' | 'VAULT_ITEM_UNREADABLE' | 'VAULT_ITEM_KIND_MISMATCH' | string };
/** ADR-0031 §6: a recovery-codes item with two or fewer codes left, from the stored count. */
export type HealthCodesLeft = { id: string; label: string; codesLeft: number };
export type VaultHealthReport = {
  asOf: string; policyId: string; checkedCount: number; attentionCount: number;
  failsCurrentRules: HealthRuleFailure[]; reused: { items: HealthItemRef[] }[];
  expired: HealthDateFinding[]; expiresSoon: HealthDateFinding[]; notChangedInOverAYear: HealthDateFinding[];
  unchecked: HealthUnchecked[];
  /** ADR-0031 §6; absent from servers before the item kinds. */
  fewRecoveryCodesLeft?: HealthCodesLeft[]; tokensWithoutExpiry?: HealthItemRef[];
};

/** Local messages only; the server's body is never shown. */
export function healthErrorMessage(status: number, code: unknown): string {
  if (status === 429 && code === 'VAULT_HEALTH_BUSY')
    return 'A password check is already running. Wait a few seconds and try again.';
  if (status === 503 && code === 'VAULT_ANCHOR_UNAVAILABLE')
    return 'Keynest could not confirm your vault against its records, so it did not check your passwords. Try again shortly, or ask whoever runs Keynest to check the vault.';
  return '';
}
