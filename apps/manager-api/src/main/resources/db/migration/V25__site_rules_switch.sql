-- ADR-0030 §3 and §9 question 1: site rules apply to Vault items unless the owner turns them off in Account settings.
-- Releases before this column ignore it, so a rollback leaves every account on its account rules.
ALTER TABLE users ADD COLUMN site_rules_enabled BOOLEAN NOT NULL DEFAULT TRUE;
