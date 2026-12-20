-- ADR-0033 §2: each browser session may reveal a bounded number of passwords in any five minutes before the owner
-- proves the account password again. One row per counted reveal, removed with its session; rows older than the window
-- are pruned when the session reveals again. Releases before this table ignore it.
CREATE TABLE browser_session_reveals (
  session_digest VARCHAR(64) NOT NULL CHECK (CHAR_LENGTH(session_digest) = 64)
    REFERENCES auth_sessions(token_digest) ON DELETE CASCADE,
  revealed_at TIMESTAMP WITH TIME ZONE NOT NULL
);
CREATE INDEX idx_browser_session_reveals ON browser_session_reveals(session_digest, revealed_at);

-- ADR-0033 §2: browser sessions issued before this release had seven days; cap them at the default limits (12 hours from
-- their creation, 30 minutes from the upgrade). Each later owner request also brings any expiry beyond the configured
-- limits down at once.
UPDATE auth_sessions
SET expires_at = LEAST(created_at + INTERVAL '12' HOUR, CURRENT_TIMESTAMP + INTERVAL '30' MINUTE)
WHERE transport_kind = 'BROWSER_COOKIE'
  AND expires_at > LEAST(created_at + INTERVAL '12' HOUR, CURRENT_TIMESTAMP + INTERVAL '30' MINUTE);
