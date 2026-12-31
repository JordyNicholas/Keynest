-- ADR-0041: an owner's saved AI provider key, one per provider, and the confirmation a browser session needs before it
-- uses one. sealed_key is the provider key sealed with Seal v2 under the owner's data key (keyring on) or the
-- environment key (keyring off), with AAD that binds the owner, key_id, row_version and the provider. key_id is random
-- for each save. second_factor_confirmed_at is confirmed_at of the second factor the key was saved under: the key works
-- only while that one is still the active one. No column holds the key or any part of it in the clear.
CREATE TABLE account_ai_keys (
  owner_id UUID NOT NULL,
  provider_id VARCHAR(32) NOT NULL,
  key_id UUID NOT NULL,
  sealed_key BYTEA NOT NULL,
  row_version BIGINT NOT NULL,
  second_factor_confirmed_at TIMESTAMP WITH TIME ZONE NOT NULL,
  saved_at TIMESTAMP WITH TIME ZONE NOT NULL,
  last_used_at TIMESTAMP WITH TIME ZONE NULL,
  refused_at TIMESTAMP WITH TIME ZONE NULL,
  PRIMARY KEY (owner_id, provider_id),
  CONSTRAINT fk_account_ai_keys_owner FOREIGN KEY (owner_id) REFERENCES users (id) ON DELETE CASCADE,
  CONSTRAINT account_ai_keys_version CHECK (row_version >= 1)
);

-- One row per confirmed browser session, removed with it. password_proved_at allows saving a key for five minutes;
-- uses_left counts down before each provider call that uses a saved key.
CREATE TABLE browser_session_ai_confirmations (
  session_digest VARCHAR(64) PRIMARY KEY CHECK (CHAR_LENGTH(session_digest) = 64)
    REFERENCES auth_sessions(token_digest) ON DELETE CASCADE,
  owner_id UUID NOT NULL,
  confirmed_at TIMESTAMP WITH TIME ZONE NOT NULL,
  password_proved_at TIMESTAMP WITH TIME ZONE NULL,
  uses_left SMALLINT NOT NULL,
  CONSTRAINT fk_browser_session_ai_confirmations_owner FOREIGN KEY (owner_id) REFERENCES users (id) ON DELETE CASCADE,
  CONSTRAINT browser_session_ai_confirmations_uses CHECK (uses_left BETWEEN 0 AND 50)
);
CREATE INDEX browser_session_ai_confirmations_owner_id ON browser_session_ai_confirmations (owner_id);

-- Wrong answers to that confirmation, kept per owner because a session can be replaced: the fifth closes it until a
-- right code or passkey, here or at sign-in.
ALTER TABLE account_second_factor ADD COLUMN ai_key_wrong_answers SMALLINT DEFAULT 0 NOT NULL;
ALTER TABLE account_second_factor ADD CONSTRAINT account_second_factor_ai_key_wrong_answers
  CHECK (ai_key_wrong_answers BETWEEN 0 AND 5);

-- Two more steps a passkey challenge can be for (V29).
ALTER TABLE passkey_ceremonies DROP CONSTRAINT passkey_ceremonies_purpose;
ALTER TABLE passkey_ceremonies ADD CONSTRAINT passkey_ceremonies_purpose CHECK (purpose IN ('REGISTER', 'SIGN_IN',
  'UNLOCK', 'ADD', 'REQUIRED', 'RECOVERY_CODES', 'DISABLE', 'AI_KEY_SAVE', 'AI_KEY_USE'));

-- The fixed results of an AI request that asked for a saved key (V32).
ALTER TABLE security_events DROP CONSTRAINT security_events_result;
ALTER TABLE security_events ADD CONSTRAINT security_events_result CHECK (result IS NULL OR result IN ('FOUND', 'NO_RULES',
  'UNREADABLE', 'NOT_USABLE', 'AI_DISABLED', 'AI_INVALID_REQUEST', 'AI_REQUEST_TOO_LARGE', 'AI_PROVIDER_UNSUPPORTED',
  'AI_POLICY_UNSUPPORTED', 'AI_CREDENTIAL_REQUIRED', 'AI_CREDENTIAL_INVALID', 'AI_RATE_LIMITED', 'AI_CAPACITY_LIMITED',
  'AI_PROVIDER_AUTH_FAILED', 'AI_TIMEOUT', 'AI_UNAVAILABLE', 'AI_INVALID_OUTPUT', 'AI_SAVED_KEYS_DISABLED',
  'AI_KEY_SESSION_REQUIRED', 'AI_KEY_CONFIRMATION_REQUIRED', 'AI_SAVED_KEY_MISSING', 'AI_SAVED_KEY_UNAVAILABLE'));
