-- ADR-0047 build step 2: agent runs. One row is one run: asked for, approved with a passkey, handed over once, and how it
-- ended. Releases before this one don't know this table, so before going back to one, start once with the switch off: that
-- ends every open run.
-- sealed_details holds the plan (the whole task as allowed, each login's item and version, the files' fingerprints, the
-- helper's session) and the names the receipt shows. It is sealed like the rows of V36, with AAD that binds the owner, the
-- run, row_version, the connection, the helper, the task, the state and every time below.
--
-- ASKED: waits for the helper to report the files. WAITING: the owner can approve or decline. APPROVED: the helper can pick
-- it up, once. RUNNING: the secrets were handed over, and nothing hands them over again. The others are ends. ends_at is
-- when an open state is over by itself. No foreign key to the connection, the helper or the task: a receipt outlives them.
CREATE TABLE agent_runs (
  id UUID PRIMARY KEY,
  owner_id UUID NOT NULL,
  connection_id UUID NOT NULL,
  helper_id UUID NOT NULL,
  task_id UUID NOT NULL,
  state VARCHAR(12) NOT NULL,
  sealed_details BYTEA NOT NULL,
  row_version BIGINT NOT NULL,
  asked_at TIMESTAMP WITH TIME ZONE NOT NULL,
  ends_at TIMESTAMP WITH TIME ZONE NULL,
  approved_at TIMESTAMP WITH TIME ZONE NULL,
  released_at TIMESTAMP WITH TIME ZONE NULL,
  ended_at TIMESTAMP WITH TIME ZONE NULL,
  CONSTRAINT fk_agent_runs_owner FOREIGN KEY (owner_id) REFERENCES users (id) ON DELETE CASCADE,
  CONSTRAINT agent_runs_state CHECK (state IN ('ASKED', 'WAITING', 'APPROVED', 'RUNNING', 'FINISHED', 'NOT_STARTED',
    'DECLINED', 'EXPIRED', 'WITHDRAWN', 'UNKNOWN')),
  CONSTRAINT agent_runs_open CHECK ((state IN ('ASKED', 'WAITING', 'APPROVED', 'RUNNING')) = (ended_at IS NULL)
    AND (ends_at IS NULL) = (ended_at IS NOT NULL)),
  CONSTRAINT agent_runs_approved CHECK (approved_at IS NOT NULL OR state NOT IN ('APPROVED', 'RUNNING', 'FINISHED',
    'NOT_STARTED', 'UNKNOWN')),
  CONSTRAINT agent_runs_released CHECK ((released_at IS NOT NULL) = (state IN ('RUNNING', 'FINISHED', 'NOT_STARTED',
    'UNKNOWN'))),
  CONSTRAINT agent_runs_version CHECK (row_version >= 1)
);
CREATE INDEX agent_runs_owner_asked ON agent_runs (owner_id, asked_at);
CREATE INDEX agent_runs_ended_at ON agent_runs (ended_at);

-- One more step a passkey challenge can be for (V36), made for one exact plan.
ALTER TABLE passkey_ceremonies DROP CONSTRAINT passkey_ceremonies_content;
ALTER TABLE passkey_ceremonies DROP CONSTRAINT passkey_ceremonies_purpose;
ALTER TABLE passkey_ceremonies ADD CONSTRAINT passkey_ceremonies_purpose CHECK (purpose IN ('REGISTER', 'SIGN_IN',
  'UNLOCK', 'ADD', 'REQUIRED', 'RECOVERY_CODES', 'DISABLE', 'AI_KEY_SAVE', 'AI_KEY_USE', 'RUN_TOKEN',
  'AGENT_APPROVE', 'AGENT_HELPER', 'AGENT_TASK', 'AGENT_ASK', 'AGENT_RUN'));
ALTER TABLE passkey_ceremonies ADD CONSTRAINT passkey_ceremonies_content CHECK ((content_digest IS NOT NULL)
  = (purpose IN ('AGENT_HELPER', 'AGENT_TASK', 'AGENT_ASK', 'AGENT_RUN')));

-- The run an event is about (V23): its ID only. No foreign key, and removed with the account, like the other IDs.
ALTER TABLE security_events ADD COLUMN agent_run_id UUID NULL;
ALTER TABLE security_events ADD CONSTRAINT security_events_agent_run CHECK (agent_run_id IS NULL
  OR action IN ('AGENT_RUN_REQUEST', 'AGENT_RUN_APPROVE', 'AGENT_RUN_DECLINE', 'AGENT_RUN_RELEASE', 'AGENT_RUN_END'));
