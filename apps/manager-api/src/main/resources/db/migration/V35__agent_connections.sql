-- ADR-0044: AI agents an owner connected. A row is the record of who was allowed what. The code and the token are kept
-- only as SHA-256 digests, and erased when the connection ends; the row stays for as long as the events that name it.
-- Releases before this one ignore both tables: before going back to one, start once with the switch off (ADR-0044,
-- Build order).
CREATE TABLE agent_clients (
  id UUID PRIMARY KEY,
  owner_id UUID NOT NULL,
  name VARCHAR(64) NOT NULL,
  return_address VARCHAR(512) NOT NULL,
  created_at TIMESTAMP WITH TIME ZONE NOT NULL,
  CONSTRAINT fk_agent_clients_owner FOREIGN KEY (owner_id) REFERENCES users (id) ON DELETE CASCADE,
  CONSTRAINT agent_clients_name CHECK (CHAR_LENGTH(name) BETWEEN 1 AND 64)
);
CREATE INDEX agent_clients_owner_id ON agent_clients (owner_id);

-- client_id is the ID the agent identifies itself with: a known agent's document address, or the one Keynest gave a
-- hand-added agent (added_client then names its row, which may be gone). The three *_recorded_at columns say when a call
-- of that tool was last written to security_events, at most once an hour.
CREATE TABLE agent_connections (
  id UUID PRIMARY KEY,
  owner_id UUID NOT NULL,
  client_id VARCHAR(256) NOT NULL,
  added_client UUID NULL,
  name VARCHAR(64) NOT NULL,
  scope VARCHAR(64) NOT NULL,
  resource VARCHAR(512) NOT NULL,
  return_address VARCHAR(512) NOT NULL,
  approved_at TIMESTAMP WITH TIME ZONE NOT NULL,
  expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
  code_expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
  code_digest BYTEA NULL,
  code_challenge VARCHAR(43) NULL,
  exchanged_at TIMESTAMP WITH TIME ZONE NULL,
  token_digest BYTEA NULL,
  last_used_on DATE NULL,
  builtin_recorded_at TIMESTAMP WITH TIME ZONE NULL,
  website_recorded_at TIMESTAMP WITH TIME ZONE NULL,
  status_recorded_at TIMESTAMP WITH TIME ZONE NULL,
  ended_at TIMESTAMP WITH TIME ZONE NULL,
  end_reason VARCHAR(32) NULL,
  end_recorded BOOLEAN DEFAULT FALSE NOT NULL,
  CONSTRAINT fk_agent_connections_owner FOREIGN KEY (owner_id) REFERENCES users (id) ON DELETE CASCADE,
  CONSTRAINT uk_agent_connections_code UNIQUE (code_digest),
  CONSTRAINT uk_agent_connections_token UNIQUE (token_digest),
  CONSTRAINT agent_connections_end CHECK ((ended_at IS NULL) = (end_reason IS NULL)),
  CONSTRAINT agent_connections_ended_empty CHECK (ended_at IS NULL OR (code_digest IS NULL AND code_challenge IS NULL
    AND token_digest IS NULL)),
  CONSTRAINT agent_connections_token CHECK (token_digest IS NULL OR exchanged_at IS NOT NULL),
  CONSTRAINT agent_connections_reason CHECK (end_reason IS NULL OR end_reason IN ('DISCONNECTED', 'SIGNED_OUT',
    'EXPIRED', 'NEVER_USED', 'CODE_REUSED', 'OWNER_SIGNED_OUT', 'AGENT_REMOVED', 'ADDRESS_CHANGED', 'SWITCHED_OFF'))
);
CREATE INDEX agent_connections_owner_id ON agent_connections (owner_id);

-- Wrong answers when approving an agent: the fifth in a row closes approving for the owner until the next browser
-- sign-in. On the account and not on its second factor, because approving also works without two-step sign-in.
ALTER TABLE users ADD COLUMN agent_wrong_answers SMALLINT DEFAULT 0 NOT NULL;
ALTER TABLE users ADD CONSTRAINT users_agent_wrong_answers CHECK (agent_wrong_answers BETWEEN 0 AND 5);

-- One more step a passkey challenge can be for (V34).
ALTER TABLE passkey_ceremonies DROP CONSTRAINT passkey_ceremonies_purpose;
ALTER TABLE passkey_ceremonies ADD CONSTRAINT passkey_ceremonies_purpose CHECK (purpose IN ('REGISTER', 'SIGN_IN',
  'UNLOCK', 'ADD', 'REQUIRED', 'RECOVERY_CODES', 'DISABLE', 'AI_KEY_SAVE', 'AI_KEY_USE', 'RUN_TOKEN',
  'AGENT_APPROVE'));

-- Which connection an agent's event is about, and which tool a call used. Never the agent's input or answer. Like
-- account_id, the ID has no foreign key and is removed with the account.
ALTER TABLE security_events ADD COLUMN agent_connection_id UUID NULL;
ALTER TABLE security_events ADD COLUMN agent_tool VARCHAR(32) NULL;
ALTER TABLE security_events ADD CONSTRAINT security_events_agent_tool CHECK (agent_tool IS NULL OR agent_tool IN (
  'keynest_builtin_rules', 'keynest_website_rules', 'keynest_status'));
