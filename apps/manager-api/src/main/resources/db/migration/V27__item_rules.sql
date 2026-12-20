-- ADR-0032 §5: password rules for one website-password item, confirmed by the owner (read from the page by the browser
-- companion, or typed). The item's policy ID names the SHA-256 of this string (keynest.page.<32 hex>), and the item AAD
-- binds the policy ID, so a string edited in the database no longer matches and is not used. Releases before this
-- column ignore it.
ALTER TABLE vault_items ADD COLUMN item_rules VARCHAR(2048);
ALTER TABLE vault_items ADD CONSTRAINT vault_items_item_rules_check CHECK (item_rules IS NULL OR kind = 'login');
