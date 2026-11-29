-- Existing sessions retain their bearer authority; no cookie sessions are issued by this release.
ALTER TABLE auth_sessions
  ADD COLUMN transport_kind VARCHAR(16) NOT NULL DEFAULT 'BEARER';

ALTER TABLE auth_sessions
  -- CASE avoids H2 retaining the migration connection in an optimized constant-set CHECK.
  ADD CONSTRAINT ck_auth_sessions_transport CHECK (
    CASE transport_kind WHEN 'BEARER' THEN TRUE WHEN 'BROWSER_COOKIE' THEN TRUE ELSE FALSE END
  );
