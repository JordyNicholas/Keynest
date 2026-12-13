-- ADR-0025 §1: the item generation, a 64-bit counter that starts at 1 and rises by one in the same transaction as every
-- write that seals a new envelope. The rollback anchor records it (ADR-0025 §2). Existing rows start at 1.
ALTER TABLE vault_items ADD COLUMN generation BIGINT DEFAULT 1 NOT NULL;
ALTER TABLE vault_items ADD CONSTRAINT vault_items_generation_check CHECK (generation >= 1);
