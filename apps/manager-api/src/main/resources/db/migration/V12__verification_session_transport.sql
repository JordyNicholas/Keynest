-- Explicitly preserve old owner proofs as BEARER; never infer cookie authority from a parent label.
ALTER TABLE verification_challenges ADD COLUMN session_transport VARCHAR(16);
UPDATE verification_challenges SET session_transport = 'BEARER' WHERE purpose = 'EXISTING_OWNER';
ALTER TABLE verification_challenges ADD CONSTRAINT ck_verification_session_transport CHECK (
  -- Match V10's CASE form: do not retain H2's migration session in a constant-set IN expression.
  CASE purpose
    WHEN 'NEW_ACCOUNT' THEN session_transport IS NULL
    WHEN 'EXISTING_OWNER' THEN
      CASE session_transport WHEN 'BEARER' THEN TRUE WHEN 'BROWSER_COOKIE' THEN TRUE ELSE FALSE END
    ELSE FALSE
  END
);
