export type VaultItem = {
  id: string;
  label: string;
  url?: string;
  username?: string;
  policyId: string;
  expiresAt?: string;
  lastRotatedAt?: string;
  notifyBeforeDays?: number;
  createdAt?: string;
  updatedAt?: string;
  /** The item differs from the server's rollback record (ADR-0025): only its ID is sent. */
  unavailable?: boolean;
  /** Why it is unavailable: `rollback_anchor` (ADR-0025) or `kind_mismatch` (ADR-0031 §2). */
  unavailableReason?: string | null;
  /** ADR-0031: the kind of secret; a missing kind is a website password (`login`). */
  kind?: string | null;
  /** Recovery codes only: how many codes are left, stored beside the item (ADR-0031 §5). */
  codesLeft?: number | null;
  /** Authenticator keys and recovery codes: the login item they belong to (ADR-0031 §3). */
  forItem?: string | null;
  /** ADR-0036 §2: the login this item belongs to is in Recently deleted. */
  forItemDeleted?: boolean | null;
  /** ADR-0032 §5: the owner's own password rules bound to this website-password item, if any. */
  itemRules?: string | null;
  /** The policy ID names the item's own rules but the stored string no longer matches it. */
  itemRulesUnavailable?: boolean | null;
};
