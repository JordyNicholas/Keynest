-- ADR-0035 §1: an item's label, URL, username, own password rules and full policy ID, sealed as one Seal v2 envelope
-- under the owner's data key (or the environment vault key with the keyring off). Once an item is sealed its plain
-- label, url, username and item_rules columns are NULL, and policy_id keeps only the ID's family (§3). Items written by
-- an earlier release, or in the plain-again mode (KEYNEST_VAULT_METADATA=plain, §7), keep metadata_envelope NULL and
-- their plain columns. Releases before this migration ignore the column and need the plain-again run first.
ALTER TABLE vault_items ADD COLUMN metadata_envelope BYTEA;
ALTER TABLE vault_items ALTER COLUMN label DROP NOT NULL;
