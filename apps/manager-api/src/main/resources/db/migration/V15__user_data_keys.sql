-- ADR-0026 §1: per-user data keys, each wrapped by a keyring master key. Rows exist only with the keyring on.
-- active_user_id equals user_id on the user's one active key and is NULL otherwise, so the unique constraint allows
-- at most one active key per user on both H2 and PostgreSQL (NULLs never collide). master_key_id is bookkeeping: the
-- wrapped key's authenticated envelope names the master key that opens it.
CREATE TABLE user_data_keys (
  data_key_id VARCHAR(35) NOT NULL,
  user_id UUID NOT NULL,
  wrapped_key BYTEA NOT NULL,
  master_key_id VARCHAR(35) NOT NULL,
  state VARCHAR(16) NOT NULL,
  active_user_id UUID,
  encryption_count BIGINT NOT NULL,
  created_at TIMESTAMP WITH TIME ZONE NOT NULL,
  updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
  CONSTRAINT pk_user_data_keys PRIMARY KEY (data_key_id),
  CONSTRAINT fk_user_data_keys_user FOREIGN KEY (user_id) REFERENCES users (id) ON DELETE CASCADE,
  CONSTRAINT uk_user_data_keys_active UNIQUE (active_user_id),
  CONSTRAINT ck_user_data_keys_state CHECK (state IN ('active', 'retiring')),
  CONSTRAINT ck_user_data_keys_active CHECK (
    (state = 'active' AND active_user_id IS NOT NULL AND active_user_id = user_id)
    OR (state = 'retiring' AND active_user_id IS NULL)),
  CONSTRAINT ck_user_data_keys_count CHECK (encryption_count >= 0),
  CONSTRAINT ck_user_data_keys_ids CHECK (data_key_id LIKE 'dk:%' AND master_key_id LIKE 'mk:%')
);
CREATE INDEX idx_user_data_keys_user ON user_data_keys (user_id);
