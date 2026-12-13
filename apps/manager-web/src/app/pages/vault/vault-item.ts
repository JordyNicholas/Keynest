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
};
