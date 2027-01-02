-- ADR-0047 build step 1: the setup for agent runs. Nothing here releases a login. Releases before this one don't know
-- these tables, so before going back to one, start once with the switch off: that empties all but agent_helpers.
-- Every sealed_details is sealed with Seal v2 under the owner's data key (keyring on) or the environment key (keyring
-- off), with AAD that binds the table, the owner, the row, row_version, its state or digest, and its end.
--
-- A program an owner starts on their computer, by name.
CREATE TABLE agent_helpers (
  id UUID PRIMARY KEY,
  owner_id UUID NOT NULL,
  sealed_details BYTEA NOT NULL,
  row_version BIGINT NOT NULL,
  created_at TIMESTAMP WITH TIME ZONE NOT NULL,
  CONSTRAINT fk_agent_helpers_owner FOREIGN KEY (owner_id) REFERENCES users (id) ON DELETE CASCADE,
  CONSTRAINT agent_helpers_version CHECK (row_version >= 1)
);
CREATE INDEX agent_helpers_owner_id ON agent_helpers (owner_id);

-- At most one per helper: a start code that waits to be used (five minutes), or the session it was exchanged for (twelve
-- hours). Only the SHA-256 digest of either is kept. Ending one deletes its row. last_seen_at is not sealed.
CREATE TABLE agent_helper_sessions (
  helper_id UUID PRIMARY KEY,
  owner_id UUID NOT NULL,
  kind VARCHAR(8) NOT NULL,
  digest BYTEA NOT NULL,
  sealed_details BYTEA NOT NULL,
  row_version BIGINT NOT NULL,
  started_at TIMESTAMP WITH TIME ZONE NOT NULL,
  expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
  last_seen_at TIMESTAMP WITH TIME ZONE NULL,
  CONSTRAINT uk_agent_helper_sessions_digest UNIQUE (digest),
  CONSTRAINT fk_agent_helper_sessions_helper FOREIGN KEY (helper_id) REFERENCES agent_helpers (id) ON DELETE CASCADE,
  CONSTRAINT fk_agent_helper_sessions_owner FOREIGN KEY (owner_id) REFERENCES users (id) ON DELETE CASCADE,
  CONSTRAINT agent_helper_sessions_kind CHECK (kind IN ('CODE', 'SESSION')),
  CONSTRAINT agent_helper_sessions_version CHECK (row_version >= 1)
);
CREATE INDEX agent_helper_sessions_owner_id ON agent_helper_sessions (owner_id);
CREATE INDEX agent_helper_sessions_expires_at ON agent_helper_sessions (expires_at);

-- A command from a helper's own task file, as it last reported it, and the login for each variable once the owner allowed
-- it. NEW: never allowed. CHANGED: allowed once, and its entry in the file is another one since.
CREATE TABLE agent_tasks (
  id UUID PRIMARY KEY,
  owner_id UUID NOT NULL,
  helper_id UUID NOT NULL,
  state VARCHAR(8) NOT NULL,
  sealed_details BYTEA NOT NULL,
  row_version BIGINT NOT NULL,
  reported_at TIMESTAMP WITH TIME ZONE NOT NULL,
  allowed_at TIMESTAMP WITH TIME ZONE NULL,
  CONSTRAINT fk_agent_tasks_helper FOREIGN KEY (helper_id) REFERENCES agent_helpers (id) ON DELETE CASCADE,
  CONSTRAINT fk_agent_tasks_owner FOREIGN KEY (owner_id) REFERENCES users (id) ON DELETE CASCADE,
  CONSTRAINT agent_tasks_state CHECK (state IN ('NEW', 'ALLOWED', 'CHANGED')),
  CONSTRAINT agent_tasks_allowed CHECK ((state = 'ALLOWED') = (allowed_at IS NOT NULL)),
  CONSTRAINT agent_tasks_version CHECK (row_version >= 1)
);
CREATE INDEX agent_tasks_owner_id ON agent_tasks (owner_id);
CREATE INDEX agent_tasks_helper_id ON agent_tasks (helper_id);

-- "May ask to run tasks" for one connected agent (V35), for 1 or 7 days and never past the connection's own end.
CREATE TABLE agent_ask_permissions (
  connection_id UUID PRIMARY KEY,
  owner_id UUID NOT NULL,
  sealed_details BYTEA NOT NULL,
  row_version BIGINT NOT NULL,
  allowed_at TIMESTAMP WITH TIME ZONE NOT NULL,
  expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
  CONSTRAINT fk_agent_ask_permissions_connection FOREIGN KEY (connection_id) REFERENCES agent_connections (id)
    ON DELETE CASCADE,
  CONSTRAINT fk_agent_ask_permissions_owner FOREIGN KEY (owner_id) REFERENCES users (id) ON DELETE CASCADE,
  CONSTRAINT agent_ask_permissions_version CHECK (row_version >= 1)
);
CREATE INDEX agent_ask_permissions_owner_id ON agent_ask_permissions (owner_id);

-- Three more steps a passkey challenge can be for (V35). Each is made for one exact thing: content_digest is the SHA-256
-- digest of what the owner was shown.
ALTER TABLE passkey_ceremonies ADD COLUMN content_digest BYTEA NULL;
ALTER TABLE passkey_ceremonies DROP CONSTRAINT passkey_ceremonies_purpose;
ALTER TABLE passkey_ceremonies ADD CONSTRAINT passkey_ceremonies_purpose CHECK (purpose IN ('REGISTER', 'SIGN_IN',
  'UNLOCK', 'ADD', 'REQUIRED', 'RECOVERY_CODES', 'DISABLE', 'AI_KEY_SAVE', 'AI_KEY_USE', 'RUN_TOKEN',
  'AGENT_APPROVE', 'AGENT_HELPER', 'AGENT_TASK', 'AGENT_ASK'));
ALTER TABLE passkey_ceremonies ADD CONSTRAINT passkey_ceremonies_content CHECK ((content_digest IS NOT NULL)
  = (purpose IN ('AGENT_HELPER', 'AGENT_TASK', 'AGENT_ASK')));
