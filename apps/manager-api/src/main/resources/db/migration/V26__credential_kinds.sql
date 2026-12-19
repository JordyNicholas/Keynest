-- ADR-0031 §2: the kind of secret each Vault item holds. Existing rows become website passwords ('login') with no
-- envelope rewritten. A non-login item records its kind's policy ID (keynest.kind.<kind>.v1), which the item AAD
-- already binds, so the API refuses a row whose kind and policy ID disagree. Releases before this column ignore it.
ALTER TABLE vault_items ADD COLUMN kind VARCHAR(32) DEFAULT 'login' NOT NULL;
ALTER TABLE vault_items ADD CONSTRAINT vault_items_kind_check
  CHECK (kind IN ('login', 'backup-passphrase', 'api-token', 'authenticator-key', 'recovery-codes'));
-- ADR-0031 §5: how many recovery codes are left, kept beside the sealed list (recovery-codes items only).
ALTER TABLE vault_items ADD COLUMN codes_left INTEGER;
ALTER TABLE vault_items ADD CONSTRAINT vault_items_codes_left_check
  CHECK ((kind = 'recovery-codes' AND codes_left BETWEEN 1 AND 50) OR (kind <> 'recovery-codes' AND codes_left IS NULL));
-- ADR-0031 §3: the optional For link from an authenticator key or recovery codes to their login item. Deleting the
-- login item clears the link.
ALTER TABLE vault_items ADD COLUMN for_item UUID;
ALTER TABLE vault_items ADD CONSTRAINT fk_vault_items_for_item
  FOREIGN KEY (for_item) REFERENCES vault_items (id) ON DELETE SET NULL;
ALTER TABLE vault_items ADD CONSTRAINT vault_items_for_item_check
  CHECK (for_item IS NULL OR kind IN ('authenticator-key', 'recovery-codes'));
-- Deleting a row looks up the rows that link to it, so the links are indexed. Only linked rows carry a value.
CREATE INDEX idx_vault_items_for_item ON vault_items (for_item);
