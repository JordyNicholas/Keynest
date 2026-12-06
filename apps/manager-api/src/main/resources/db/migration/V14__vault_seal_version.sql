-- ADR-0024 / #450: the Seal format of each vault envelope (1 or 2), kept in step with envelope_bytes by the
-- application. NULL means "not yet recorded"; the migration classifies such rows from their envelope bytes.
-- The value is bookkeeping only: reads always parse the envelope itself, and the format floor is enforced there.
ALTER TABLE vault_items ADD COLUMN seal_version SMALLINT;
ALTER TABLE vault_items ADD CONSTRAINT vault_items_seal_version_check CHECK (seal_version IS NULL OR seal_version IN (1, 2));
