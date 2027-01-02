-- H2 form of remove-second-factor.sql (ADR-0029 §5), for a file-backed H2 database. Confirm the person's identity
-- outside Keynest first, and stop the API: an H2 file database takes one writer. In H2's Shell on that database:
--   SET @owner_email = 'owner@example.com';
--   RUNSCRIPT FROM 'apps/manager-api/src/main/resources/recovery/remove-second-factor-h2.sql';
-- Keeps the account, its password and its Vault. Signs out every session of that owner. Safe to run again. An address
-- that matches no account changes nothing, so check the result with the query in the operator guide. NOT a
-- startup/Flyway script.
DELETE FROM second_factor_challenges WHERE owner_id IN (SELECT id FROM users WHERE LOWER(email) = LOWER(@owner_email));
DELETE FROM passkey_ceremonies WHERE owner_id IN (SELECT id FROM users WHERE LOWER(email) = LOWER(@owner_email));
DELETE FROM account_passkeys WHERE owner_id IN (SELECT id FROM users WHERE LOWER(email) = LOWER(@owner_email));
DELETE FROM account_ai_keys WHERE owner_id IN (SELECT id FROM users WHERE LOWER(email) = LOWER(@owner_email));
DELETE FROM account_recovery_codes WHERE owner_id IN (SELECT id FROM users WHERE LOWER(email) = LOWER(@owner_email));
DELETE FROM account_second_factor WHERE owner_id IN (SELECT id FROM users WHERE LOWER(email) = LOWER(@owner_email));
DELETE FROM run_tokens WHERE owner_id IN (SELECT id FROM users WHERE LOWER(email) = LOWER(@owner_email));
DELETE FROM agent_runs WHERE ended_at IS NULL
  AND owner_id IN (SELECT id FROM users WHERE LOWER(email) = LOWER(@owner_email));
DELETE FROM agent_helper_sessions WHERE owner_id IN (SELECT id FROM users WHERE LOWER(email) = LOWER(@owner_email));
DELETE FROM agent_ask_permissions WHERE owner_id IN (SELECT id FROM users WHERE LOWER(email) = LOWER(@owner_email));
DELETE FROM auth_sessions WHERE user_id IN (SELECT id FROM users WHERE LOWER(email) = LOWER(@owner_email));
