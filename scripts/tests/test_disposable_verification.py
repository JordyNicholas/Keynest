"""Proof fixtures accept only digests and cannot target an ordinary installation."""
import os
from pathlib import Path
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import disposable_verification as verification


class DisposableVerificationGuards(unittest.TestCase):
  email = 'csp-' + 'a' * 36 + '@example.invalid'
  digest = 'a' * 64

  @patch.object(verification.subprocess, 'run')
  def test_refuses_ordinary_projects_addresses_and_unreviewed_compose_files(self, run):
    for project in ('', 'keynest', 'production', 'keynest-ci-1-1-extra'):
      with patch.dict(os.environ, {'COMPOSE_PROJECT_NAME': project}), self.assertRaises(ValueError):
        verification.seed(self.email, self.digest, 'NEW_ACCOUNT')
    with patch.dict(os.environ, {'COMPOSE_PROJECT_NAME': 'keynest-ci-1-1'}):
      for email in ('owner@example.com', self.email.replace('@', "'@")):
        with self.assertRaises(ValueError):
          verification.seed(email, self.digest, 'NEW_ACCOUNT')
      with self.assertRaises(ValueError):
        verification.seed(self.email, self.digest, 'NEW_ACCOUNT', compose_file='/tmp/other.yml')
    run.assert_not_called()

  @patch.object(verification.subprocess, 'run')
  def test_refuses_non_digest_material_wrong_purpose_and_missing_or_extra_binding(self, run):
    with patch.dict(os.environ, {'COMPOSE_PROJECT_NAME': 'keynest-ci-1-1'}):
      for digest, purpose, session in [('x' * 43, 'NEW_ACCOUNT', None), ("'" * 64, 'NEW_ACCOUNT', None),
        (self.digest, 'UNKNOWN', None), (self.digest, 'EXISTING_OWNER', None),
        (self.digest, 'NEW_ACCOUNT', self.digest), (self.digest, 'EXISTING_OWNER', 'x' * 43)]:
        with self.subTest(purpose=purpose), self.assertRaises(ValueError):
          verification.seed(self.email, digest, purpose, session)
    run.assert_not_called()

  @patch.object(verification.subprocess, 'run')
  def test_seed_uses_bounded_stdin_only_reference_state_with_no_output(self, run):
    with patch.dict(os.environ, {'COMPOSE_PROJECT_NAME': 'keynest-ci-1-1'}):
      verification.seed(self.email, self.digest, 'EXISTING_OWNER', 'b' * 64)
    args, options = run.call_args
    self.assertNotIn(self.digest, str(args))
    self.assertIn(b'token_digest,token_expires_at', options['input'])
    self.assertIn(b's.expires_at>CURRENT_TIMESTAMP', options['input'])
    self.assertTrue(b"s.transport_kind='BEARER'" in options['input'])
    self.assertTrue(b'session_digest,session_transport,created_at' in options['input'])
    self.assertTrue(b"','BEARER',CURRENT_TIMESTAMP" in options['input'])
    self.assertNotIn(b'INSERT INTO users', options['input'])
    self.assertNotIn(b'password', options['input'])
    self.assertIs(options['stdout'], verification.subprocess.DEVNULL)
    self.assertIs(options['stderr'], verification.subprocess.DEVNULL)
    self.assertEqual(options['timeout'], 15)
    with patch.dict(os.environ, {'COMPOSE_PROJECT_NAME': 'keynest-ci-1-1'}):
      verification.seed(self.email, self.digest, 'NEW_ACCOUNT')
    self.assertTrue(b"'NEW_ACCOUNT',NULL,NULL,NULL,CURRENT_TIMESTAMP" in run.call_args.kwargs['input'])


if __name__ == '__main__':
  unittest.main()
