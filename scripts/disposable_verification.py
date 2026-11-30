"""Seed digest-only browser proof state only in a guarded disposable CI database.

No raw token/password input or output; no production endpoint or bootstrap user.
Browser fixtures mint random material in memory and submit only its digest here.
"""
import argparse
from pathlib import Path
import re
import subprocess
import uuid
from disposable_accounts import validate_fixture_environment


def seed(email, digest, purpose, session_digest=None, compose_file='deploy/docker-compose.yml'):
  validate_fixture_environment(email, compose_file)
  if not re.fullmatch(r'[0-9a-f]{64}', digest or ''):
    raise ValueError('requires a digest only')
  if purpose not in ('NEW_ACCOUNT', 'EXISTING_OWNER'):
    raise ValueError('invalid fixture purpose')
  if (purpose == 'EXISTING_OWNER') != bool(session_digest):
    raise ValueError('invalid fixture binding')
  if session_digest and not re.fullmatch(r'[0-9a-f]{64}', session_digest):
    raise ValueError('requires a session digest only')
  generation, claim = str(uuid.uuid4()), str(uuid.uuid4())
  binding = ("u.id,'" + session_digest + "','BEARER'" if session_digest else 'NULL,NULL,NULL')
  source = (" FROM users u JOIN auth_sessions s ON s.user_id=u.id WHERE u.email='" + email
    + "' AND s.token_digest='" + session_digest + "' AND s.transport_kind='BEARER' AND s.expires_at>CURRENT_TIMESTAMP" if session_digest else '')
  sql = ("BEGIN; INSERT INTO verification_recipients(recipient_key,created_at) VALUES ('" + email
    + "',CURRENT_TIMESTAMP) ON CONFLICT DO NOTHING; DELETE FROM verification_challenges WHERE recipient_key='" + email
    + "' AND purpose='" + purpose + "'; INSERT INTO verification_challenges(id,recipient_key,delivery_address,purpose,owner_id,session_digest,session_transport,created_at,intent_expires_at,token_digest,token_expires_at) SELECT '"
    + generation + "','" + email + "','" + email + "','" + purpose + "'," + binding
    + ",CURRENT_TIMESTAMP,CURRENT_TIMESTAMP+INTERVAL '5 minutes','" + digest
    + "',CURRENT_TIMESTAMP+INTERVAL '10 minutes'" + source + "; INSERT INTO verification_delivery_jobs(challenge_id,status,claim_id,claim_until,created_at) VALUES ('"
    + generation + "','CLAIMED','" + claim + "',CURRENT_TIMESTAMP+INTERVAL '30 seconds',CURRENT_TIMESTAMP); COMMIT;\n")
  subprocess.run(['docker', 'compose', '-f', compose_file, 'exec', '-T', 'postgres', 'sh', '-c',
    'exec psql -q -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB"'], input=sql.encode(),
    stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=True, timeout=15, cwd=Path(__file__).resolve().parents[1])


if __name__ == '__main__':
  parser = argparse.ArgumentParser(description=__doc__)
  parser.add_argument('--disposable', action='store_true', required=True)
  parser.add_argument('--email', required=True)
  parser.add_argument('--digest', required=True)
  parser.add_argument('--purpose', required=True, choices=['NEW_ACCOUNT', 'EXISTING_OWNER'])
  parser.add_argument('--session-digest')
  args = parser.parse_args()
  try:
    seed(args.email, args.digest, args.purpose, args.session_digest)
  except Exception:
    raise SystemExit('Disposable verification setup failed (details suppressed)')
