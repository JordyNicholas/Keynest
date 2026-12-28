-- ADR-0039 follow-up: the fixed result of an AI request, so an operator can tell a suggestion that found no rules
-- from one whose answer Keynest couldn't read, and which fixed failure code an AI request ended with. Only the two AI
-- actions have one; never text from the owner or the provider. Releases before this one ignore the column.
ALTER TABLE security_events ADD COLUMN result VARCHAR(32) NULL;
ALTER TABLE security_events ADD CONSTRAINT security_events_result CHECK (result IS NULL OR result IN ('FOUND', 'NO_RULES',
  'UNREADABLE', 'NOT_USABLE', 'AI_DISABLED', 'AI_INVALID_REQUEST', 'AI_REQUEST_TOO_LARGE', 'AI_PROVIDER_UNSUPPORTED',
  'AI_POLICY_UNSUPPORTED', 'AI_CREDENTIAL_REQUIRED', 'AI_CREDENTIAL_INVALID', 'AI_RATE_LIMITED', 'AI_CAPACITY_LIMITED',
  'AI_PROVIDER_AUTH_FAILED', 'AI_TIMEOUT', 'AI_UNAVAILABLE', 'AI_INVALID_OUTPUT'));
