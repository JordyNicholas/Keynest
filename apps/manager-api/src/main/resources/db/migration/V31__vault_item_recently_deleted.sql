-- ADR-0036 §1: an item moved to Recently deleted keeps its row, sealed as before, until it is recovered or purged.
ALTER TABLE vault_items ADD COLUMN deleted_at TIMESTAMP WITH TIME ZONE;
CREATE INDEX idx_vault_items_deleted_at ON vault_items (deleted_at);
