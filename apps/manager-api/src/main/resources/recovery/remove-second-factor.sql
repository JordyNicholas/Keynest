-- Explicit operator recovery only (ADR-0029 §5): turns off the second factor of one owner who has lost both the
-- authenticator and every recovery code. Confirm the person's identity outside Keynest first.
-- PostgreSQL, through psql with ON_ERROR_STOP and the owner's sign-in address:
--   psql --set=ON_ERROR_STOP=1 --set=owner_email='owner@example.com' --file=remove-second-factor.sql
-- Keeps the account, its password and its Vault. Signs out every session of that owner. The API may keep running:
-- the owner row lock below is the one that sign-in, setup and the code step take. This is NOT a startup/Flyway script.
BEGIN;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';
CREATE TEMP TABLE second_factor_reset ON COMMIT DROP AS
  SELECT id FROM users WHERE LOWER(email) = LOWER(:'owner_email');
DO $reset$
BEGIN
  IF (SELECT COUNT(*) FROM second_factor_reset) <> 1 THEN
    RAISE EXCEPTION 'No single account has that sign-in address';
  END IF;
  PERFORM 1 FROM users WHERE id = (SELECT id FROM second_factor_reset) FOR UPDATE;
  IF NOT EXISTS (SELECT 1 FROM account_second_factor WHERE owner_id = (SELECT id FROM second_factor_reset)) THEN
    RAISE EXCEPTION 'That account has no second factor';
  END IF;
END;
$reset$;
DELETE FROM second_factor_challenges WHERE owner_id = (SELECT id FROM second_factor_reset);
-- ADR-0034 §6: passkeys and their challenges go with the second factor.
DELETE FROM passkey_ceremonies WHERE owner_id = (SELECT id FROM second_factor_reset);
DELETE FROM account_passkeys WHERE owner_id = (SELECT id FROM second_factor_reset);
-- ADR-0041 §4: saved AI provider keys work only with the second factor they were saved under.
DELETE FROM account_ai_keys WHERE owner_id = (SELECT id FROM second_factor_reset);
DELETE FROM account_recovery_codes WHERE owner_id = (SELECT id FROM second_factor_reset);
DELETE FROM account_second_factor WHERE owner_id = (SELECT id FROM second_factor_reset);
-- ADR-0043 §5: what signs the owner out everywhere also ends their run tokens.
DELETE FROM run_tokens WHERE owner_id = (SELECT id FROM second_factor_reset);
-- ADR-0047 §7: and the sessions of their helpers, every open run and every permission for an agent to ask for one.
DELETE FROM agent_runs WHERE ended_at IS NULL AND owner_id = (SELECT id FROM second_factor_reset);
DELETE FROM agent_helper_sessions WHERE owner_id = (SELECT id FROM second_factor_reset);
DELETE FROM agent_ask_permissions WHERE owner_id = (SELECT id FROM second_factor_reset);
-- Bearer and browser sessions; browser CSRF bindings follow by cascade.
DELETE FROM auth_sessions WHERE user_id = (SELECT id FROM second_factor_reset);
COMMIT;
