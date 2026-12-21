-- ADR-0034 §6: passkeys as a second factor. Public keys are not secrets, so nothing here is sealed. A passkey counts
-- only while its owner has an active second factor (account_second_factor); the cleanup job removes the others.
-- Releases before this migration ignore these tables and the passkey_required column: such an owner signs in with an
-- authenticator code or a recovery code, never with the password alone (ADR-0034 §9).
CREATE TABLE account_passkeys (
  id UUID PRIMARY KEY,
  owner_id UUID NOT NULL,
  credential_id BYTEA NOT NULL,
  public_key BYTEA NOT NULL,
  algorithm INTEGER NOT NULL,
  sign_count BIGINT NOT NULL,
  transports VARCHAR(128) NULL,
  aaguid BYTEA NULL,
  backup_eligible BOOLEAN NOT NULL,
  backed_up BOOLEAN NOT NULL,
  uv_initialized BOOLEAN NOT NULL,
  name VARCHAR(64) NOT NULL,
  created_at TIMESTAMP WITH TIME ZONE NOT NULL,
  last_used_at TIMESTAMP WITH TIME ZONE NULL,
  CONSTRAINT fk_account_passkeys_owner FOREIGN KEY (owner_id) REFERENCES users (id) ON DELETE CASCADE,
  CONSTRAINT uk_account_passkeys_credential UNIQUE (credential_id),
  CONSTRAINT account_passkeys_credential_size CHECK (OCTET_LENGTH(credential_id) BETWEEN 1 AND 1023),
  CONSTRAINT account_passkeys_algorithm CHECK (algorithm IN (-7, -8, -257)),
  CONSTRAINT account_passkeys_sign_count CHECK (sign_count BETWEEN 0 AND 4294967295),
  CONSTRAINT account_passkeys_name CHECK (CHAR_LENGTH(name) BETWEEN 1 AND 64)
);
CREATE INDEX account_passkeys_owner_id ON account_passkeys (owner_id);

-- One WebAuthn challenge per ceremony: only its SHA-256 digest, the step it is for (purpose), what it is bound to (the
-- sign-in challenge's digest, or a digest of the browser session) and a digest of the password hash it was issued
-- against. Single use, five minutes, shared by every API instance.
CREATE TABLE passkey_ceremonies (
  challenge_digest BYTEA PRIMARY KEY,
  owner_id UUID NOT NULL,
  purpose VARCHAR(16) NOT NULL,
  bound_to BYTEA NOT NULL,
  password_digest BYTEA NOT NULL,
  expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
  CONSTRAINT fk_passkey_ceremonies_owner FOREIGN KEY (owner_id) REFERENCES users (id) ON DELETE CASCADE,
  CONSTRAINT passkey_ceremonies_purpose CHECK (purpose IN ('REGISTER', 'SIGN_IN', 'UNLOCK', 'ADD', 'REQUIRED',
    'RECOVERY_CODES', 'DISABLE'))
);
CREATE INDEX passkey_ceremonies_expires_at ON passkey_ceremonies (expires_at);
CREATE INDEX passkey_ceremonies_owner_id ON passkey_ceremonies (owner_id);

-- The WebAuthn user handle: 32 random bytes made once per account, never the email.
CREATE TABLE account_passkey_handles (
  owner_id UUID PRIMARY KEY,
  user_handle BYTEA NOT NULL,
  CONSTRAINT fk_account_passkey_handles_owner FOREIGN KEY (owner_id) REFERENCES users (id) ON DELETE CASCADE,
  CONSTRAINT uk_account_passkey_handles UNIQUE (user_handle),
  CONSTRAINT account_passkey_handles_size CHECK (OCTET_LENGTH(user_handle) = 32)
);

-- ADR-0034 §1: the opt-in switch that stops authenticator codes on every route.
ALTER TABLE account_second_factor ADD COLUMN passkey_required BOOLEAN DEFAULT FALSE NOT NULL;
