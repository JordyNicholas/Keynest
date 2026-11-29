-- Empty internal state only: no browser cookie, route or CSRF filter is enabled.
CREATE TABLE browser_csrf_gate (
  id INTEGER PRIMARY KEY CHECK (id = 1),
  turn BOOLEAN NOT NULL DEFAULT FALSE
);
INSERT INTO browser_csrf_gate (id) VALUES (1);

CREATE TABLE browser_csrf_clients (
  client_key VARCHAR(64) PRIMARY KEY CHECK (CHAR_LENGTH(client_key) = 64),
  touched_at TIMESTAMP WITH TIME ZONE NOT NULL
);
CREATE INDEX idx_browser_csrf_clients_time ON browser_csrf_clients(touched_at, client_key);
CREATE TABLE browser_csrf_admissions (
  id UUID PRIMARY KEY,
  client_key VARCHAR(64) NOT NULL REFERENCES browser_csrf_clients(client_key),
  accepted_at TIMESTAMP WITH TIME ZONE NOT NULL
);
CREATE INDEX idx_browser_csrf_admissions_client ON browser_csrf_admissions(client_key, accepted_at);
CREATE INDEX idx_browser_csrf_admissions_time ON browser_csrf_admissions(accepted_at, id);

-- Authentication/bootstrap credentials are digest-only. The expected synchronizer value is
-- retrievable CSRF state, not an authentication credential; exclude it from logs/artifacts.
CREATE TABLE browser_csrf_bootstraps (
  binding_digest VARCHAR(64) PRIMARY KEY CHECK (CHAR_LENGTH(binding_digest) = 64),
  csrf_value VARCHAR(512) NOT NULL CHECK (CHAR_LENGTH(csrf_value) > 0),
  created_at TIMESTAMP WITH TIME ZONE NOT NULL,
  expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
  CHECK (expires_at > created_at)
);
CREATE INDEX idx_browser_csrf_bootstrap_expiry ON browser_csrf_bootstraps(expires_at, binding_digest);
CREATE TABLE browser_csrf_sessions (
  session_digest VARCHAR(64) PRIMARY KEY CHECK (CHAR_LENGTH(session_digest) = 64) REFERENCES auth_sessions(token_digest) ON DELETE CASCADE,
  csrf_value VARCHAR(512) NOT NULL CHECK (CHAR_LENGTH(csrf_value) > 0),
  created_at TIMESTAMP WITH TIME ZONE NOT NULL,
  expires_at TIMESTAMP WITH TIME ZONE NOT NULL,
  CHECK (expires_at > created_at)
);
CREATE INDEX idx_browser_csrf_session_expiry ON browser_csrf_sessions(expires_at, session_digest);
