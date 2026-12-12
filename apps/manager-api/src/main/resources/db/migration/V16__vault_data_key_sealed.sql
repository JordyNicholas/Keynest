-- ADR-0026 §4: whether each vault envelope names a per-user data key (TRUE) or the legacy vault key (FALSE), kept in
-- step with envelope_bytes by the application. NULL means "not yet recorded"; the keyring migration classifies such
-- rows from their envelope bytes. The value is bookkeeping only: reads always parse the envelope itself, and the
-- legacy floor is enforced there and at startup from the bytes.
ALTER TABLE vault_items ADD COLUMN data_key_sealed BOOLEAN;
