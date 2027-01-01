-- ADR-0043: an owner's run tokens, each for chosen Vault items and at most 90 days. token_digest is the SHA-256 digest
-- of the token, which is never stored. sealed_details holds the name, the variable names and the item IDs, sealed with
-- Seal v2 under the owner's data key (keyring on) or the environment key (keyring off), with AAD that binds the owner,
-- token_id, token_digest, expires_at in seconds and row_version. created_at, last_used_at and uses are not sealed.
CREATE TABLE run_tokens (
  token_id UUID PRIMARY KEY,
  owner_id UUID NOT NULL,
  token_digest BYTEA NOT NULL,
  sealed_details BYTEA NOT NULL,
  row_version BIGINT NOT NULL,
  created_at TIMESTAMP WITH TIME ZONE NOT NULL,
  expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
  last_used_at TIMESTAMP WITH TIME ZONE NULL,
  uses BIGINT NOT NULL,
  CONSTRAINT run_tokens_digest UNIQUE (token_digest),
  CONSTRAINT fk_run_tokens_owner FOREIGN KEY (owner_id) REFERENCES users (id) ON DELETE CASCADE,
  CONSTRAINT run_tokens_version CHECK (row_version >= 1),
  CONSTRAINT run_tokens_uses CHECK (uses >= 0)
);
CREATE INDEX run_tokens_owner_id ON run_tokens (owner_id);
CREATE INDEX run_tokens_expires_at ON run_tokens (expires_at);

-- The token a run token event is about (V23): its ID only, never the token, its name, a variable or an item.
ALTER TABLE security_events ADD COLUMN run_token_id UUID NULL;
ALTER TABLE security_events ADD CONSTRAINT security_events_run_token CHECK (run_token_id IS NULL
  OR action IN ('RUN_TOKEN_CREATE', 'RUN_TOKEN_REVOKE', 'RUN_TOKEN_USE'));

-- One more step a passkey challenge can be for (V33).
ALTER TABLE passkey_ceremonies DROP CONSTRAINT passkey_ceremonies_purpose;
ALTER TABLE passkey_ceremonies ADD CONSTRAINT passkey_ceremonies_purpose CHECK (purpose IN ('REGISTER', 'SIGN_IN',
  'UNLOCK', 'ADD', 'REQUIRED', 'RECOVERY_CODES', 'DISABLE', 'AI_KEY_SAVE', 'AI_KEY_USE', 'RUN_TOKEN'));
