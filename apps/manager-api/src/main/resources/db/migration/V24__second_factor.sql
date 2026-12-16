-- ADR-0029 §4: the Manager second factor. None of these tables holds a usable secret in the clear.
-- account_second_factor: one row per owner, pending during setup and active once confirmed. sealed_secret is the
-- authenticator secret sealed with Seal v2 under the owner's data key (keyring on) or the environment key (keyring off),
-- with AAD that binds the owner and row_version. last_step is the last accepted time step, so a code is never accepted
-- twice.
CREATE TABLE account_second_factor (
  owner_id UUID PRIMARY KEY,
  state VARCHAR(16) NOT NULL,
  sealed_secret BYTEA NOT NULL,
  row_version BIGINT NOT NULL,
  last_step BIGINT NULL,
  created_at TIMESTAMP WITH TIME ZONE NOT NULL,
  confirmed_at TIMESTAMP WITH TIME ZONE NULL,
  pending_expires_at TIMESTAMP WITH TIME ZONE NULL,
  CONSTRAINT fk_account_second_factor_owner FOREIGN KEY (owner_id) REFERENCES users (id) ON DELETE CASCADE,
  CONSTRAINT account_second_factor_state CHECK (state IN ('pending', 'active')),
  CONSTRAINT account_second_factor_pending CHECK ((state = 'pending' AND pending_expires_at IS NOT NULL
    AND confirmed_at IS NULL) OR (state = 'active' AND pending_expires_at IS NULL AND confirmed_at IS NOT NULL)),
  CONSTRAINT account_second_factor_version CHECK (row_version >= 1)
);
CREATE INDEX account_second_factor_pending_expires_at ON account_second_factor (pending_expires_at);

-- Recovery codes: only the SHA-256 digest of each 80-bit code. used_at is set in the transaction that uses it.
CREATE TABLE account_recovery_codes (
  owner_id UUID NOT NULL,
  code_digest BYTEA NOT NULL,
  used_at TIMESTAMP WITH TIME ZONE NULL,
  PRIMARY KEY (owner_id, code_digest),
  CONSTRAINT fk_account_recovery_codes_owner FOREIGN KEY (owner_id) REFERENCES users (id) ON DELETE CASCADE
);

-- Sign-in challenges between the password step and the code step, shared by every API instance. Only the SHA-256 of
-- the challenge, the transport that started it and a SHA-256 of the password hash it was issued against are kept.
CREATE TABLE second_factor_challenges (
  challenge_digest BYTEA PRIMARY KEY,
  owner_id UUID NOT NULL,
  transport VARCHAR(16) NOT NULL,
  password_digest BYTEA NOT NULL,
  attempts_left SMALLINT NOT NULL,
  expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
  CONSTRAINT fk_second_factor_challenges_owner FOREIGN KEY (owner_id) REFERENCES users (id) ON DELETE CASCADE,
  CONSTRAINT second_factor_challenges_transport CHECK (transport IN ('BEARER', 'BROWSER_COOKIE')),
  CONSTRAINT second_factor_challenges_attempts CHECK (attempts_left BETWEEN 1 AND 5)
);
CREATE INDEX second_factor_challenges_expires_at ON second_factor_challenges (expires_at);
CREATE INDEX second_factor_challenges_owner_id ON second_factor_challenges (owner_id);
