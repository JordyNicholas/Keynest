-- Explicit operator recovery only. Stop ALL API/worker instances before running.
-- Retain the restored database and its matching installation key; select the intended V9+ database.
-- psql must use ON_ERROR_STOP=1. This is NOT a startup/Flyway script.
BEGIN;
SET LOCAL lock_timeout = '5s';
SET LOCAL statement_timeout = '30s';
LOCK TABLE users, auth_sessions, verification_gate, verification_challenges, verification_delivery_jobs
  IN ACCESS EXCLUSIVE MODE;
-- V11 state is optional only for prior V9/V10 databases. Refuse a partial V11 schema.
DO $recovery$
BEGIN
  IF to_regclass('browser_csrf_gate') IS NOT NULL OR to_regclass('browser_csrf_bootstraps') IS NOT NULL
    OR to_regclass('browser_csrf_sessions') IS NOT NULL OR to_regclass('browser_csrf_clients') IS NOT NULL
    OR to_regclass('browser_csrf_admissions') IS NOT NULL THEN
    IF to_regclass('browser_csrf_gate') IS NULL OR to_regclass('browser_csrf_bootstraps') IS NULL
      OR to_regclass('browser_csrf_sessions') IS NULL OR to_regclass('browser_csrf_clients') IS NULL
      OR to_regclass('browser_csrf_admissions') IS NULL THEN
      RAISE EXCEPTION 'Incomplete browser CSRF recovery schema';
    END IF;
    EXECUTE 'LOCK TABLE browser_csrf_gate, browser_csrf_bootstraps, browser_csrf_sessions,
      browser_csrf_clients, browser_csrf_admissions IN ACCESS EXCLUSIVE MODE';
    EXECUTE 'DELETE FROM browser_csrf_bootstraps';
    EXECUTE 'DELETE FROM browser_csrf_sessions';
  END IF;
END;
$recovery$;
-- Cascades reference-only jobs; keep rolling quota events and existing account/Vault state.
DELETE FROM verification_challenges;
-- Revoke every restored session across namespaces, including initiating legacy-verification sessions.
DELETE FROM auth_sessions;
-- V24 second-factor sign-in challenges are optional for older databases. Restored second-factor secrets and recovery
-- codes are account state and stay as restored, like passwords.
DO $second_factor$
BEGIN
  IF to_regclass('second_factor_challenges') IS NOT NULL THEN
    EXECUTE 'DELETE FROM second_factor_challenges';
  END IF;
END;
$second_factor$;
-- V33 saved AI provider keys (ADR-0041 §7) are optional for older databases. A restore could bring back a key its owner
-- has removed since, so every saved key goes; owners save theirs again.
DO $saved_ai_keys$
BEGIN
  IF to_regclass('account_ai_keys') IS NOT NULL THEN
    EXECUTE 'DELETE FROM account_ai_keys';
  END IF;
END;
$saved_ai_keys$;
-- V34 run tokens (ADR-0043 §5) are optional for older databases. A restore could bring back a revoked one, so every token
-- goes; owners make new ones.
DO $run_tokens$
BEGIN
  IF to_regclass('run_tokens') IS NOT NULL THEN
    EXECUTE 'DELETE FROM run_tokens';
  END IF;
END;
$run_tokens$;
-- V35 connected AI agents (ADR-0044 §4) are optional for older databases. A restore could bring back a connection its
-- owner has ended since, so every connection goes. Agents that owners added by hand stay: alone they allow nothing.
DO $agent_connections$
BEGIN
  IF to_regclass('agent_connections') IS NOT NULL THEN
    EXECUTE 'DELETE FROM agent_connections';
  END IF;
END;
$agent_connections$;
-- V36 agent runs (ADR-0047 §7) are optional for older databases. A restore could bring back a helper's session, a task
-- its owner no longer allows or a permission to ask, so all of them go. Permissions went with their connections above. The
-- helpers' names stay: a helper reports its tasks again when its owner starts it.
DO $agent_runs$
BEGIN
  IF to_regclass('agent_helpers') IS NOT NULL THEN
    EXECUTE 'DELETE FROM agent_helper_sessions';
    EXECUTE 'DELETE FROM agent_tasks';
    EXECUTE 'DELETE FROM agent_ask_permissions';
  END IF;
END;
$agent_runs$;
-- V37 open runs (ADR-0047 §5) are optional too: an approved one could be handed its login again. Receipts stay.
DO $open_agent_runs$
BEGIN
  IF to_regclass('agent_runs') IS NOT NULL THEN
    EXECUTE 'DELETE FROM agent_runs WHERE ended_at IS NULL';
  END IF;
END;
$open_agent_runs$;
COMMIT;
