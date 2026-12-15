-- ADR-0027 §7: durable security events, with the same fixed fields as the security_event log line.
-- account_id is the owner of a signed-in request, never set for a failed sign-in or a background job. It has no foreign
-- key, because the key's check would lock owner rows that sign-in and password changes lock too; the daily retention
-- run removes the account ID of events whose account was deleted, and the events stay. item_id and mismatch belong to anchor mismatches only, and
-- counts holds the named counts of anchor re-anchors and compactions; the application checks both against a fixed list.
-- No email address, client address, path, header, label or secret is stored. The log stays the complete copy.
CREATE TABLE security_events (
  event_id UUID PRIMARY KEY,
  schema_version SMALLINT NOT NULL,
  occurred_at TIMESTAMP WITH TIME ZONE NOT NULL,
  action VARCHAR(64) NOT NULL,
  outcome VARCHAR(16) NOT NULL,
  http_status SMALLINT NOT NULL,
  account_id UUID NULL,
  item_id UUID NULL,
  mismatch VARCHAR(16) NULL,
  counts VARCHAR(512) NULL,
  CONSTRAINT security_events_schema_version CHECK (schema_version = 1),
  CONSTRAINT security_events_outcome CHECK (outcome IN ('SUCCESS', 'REJECTED', 'ERROR', 'OTHER')),
  CONSTRAINT security_events_http_status CHECK (http_status = 0 OR http_status BETWEEN 100 AND 599),
  CONSTRAINT security_events_mismatch CHECK (mismatch IS NULL OR mismatch IN ('older', 'newer', 'changed', 'unknown', 'missing'))
);
CREATE INDEX security_events_occurred_at ON security_events (occurred_at);
CREATE INDEX security_events_account_id ON security_events (account_id);
