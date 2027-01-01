import contextlib
import io
import sys
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import own_model_check  # noqa: E402

OWN = {'id': 'custom-1', 'name': 'Local model', 'model': 'small:1b', 'tried': False, 'needsKey': False,
  'ownServer': 'private'}


class FakeClient:
  """Keynest as the check sees it; each test changes what it answers."""

  def __init__(self, policy=None, explain=(200, {}), suggest=(200, {'found': False, 'reason': 'NO_RULES'})):
    self.policy = {'aiProviders': [OWN]} if policy is None else policy
    self.explain, self.suggest = explain, suggest
    self.bearer = 'synthetic'
    self.sent = []

  def get(self, path):
    return 200, self.policy

  def post(self, path, body, key=None):
    self.sent.append((path, body, key))
    if path == '/ai/policy/explain':
      return self.explain
    if path == '/ai/rules/suggest':
      return self.suggest(body) if callable(self.suggest) else self.suggest
    return 200, {'token': 'synthetic'}


class OwnModelCheckTest(unittest.TestCase):
  def run_check(self, client):
    out = io.StringIO()
    with mock.patch.object(own_model_check, 'Client', return_value=client), \
        mock.patch.object(own_model_check, 'seed') as seed, \
        contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
      code = own_model_check.main(['--disposable'], sleep=lambda seconds: None)
    self.assertRegex(seed.call_args.args[0], r'^compose-[0-9a-f]{24}@example\.invalid$')
    return code, out.getvalue()

  def test_passes_when_the_model_answers_and_records_the_score(self):
    answers = iter([(200, {'found': True, 'rules': 'minlength: 8;'}), (502, {'error': 'AI_INVALID_OUTPUT'})])
    client = FakeClient(suggest=lambda body: next(answers, (200, {'found': False, 'reason': 'UNREADABLE'})))
    code, output = self.run_check(client)
    self.assertEqual(code, 0, output)
    self.assertIn('small:1b: ', output)
    self.assertIn('1 accepted', output)
    suggests = [sent for sent in client.sent if sent[0] == '/ai/rules/suggest']
    self.assertEqual(len(suggests), 20)
    self.assertTrue(all(key is None for _, _, key in client.sent))

  def test_fails_when_requests_do_not_reach_the_model(self):
    for error in ('AI_UNAVAILABLE', 'AI_TIMEOUT', 'AI_CAPACITY_LIMITED'):
      code, output = self.run_check(FakeClient(suggest=(502, {'error': error})))
      self.assertEqual(code, 1)
      self.assertIn(error, output)
    client = FakeClient(explain=(504, {'error': 'AI_TIMEOUT'}))
    code, _ = self.run_check(client)
    self.assertEqual(code, 1)
    self.assertEqual(len([sent for sent in client.sent if sent[0] == '/ai/policy/explain']), 2)

  def test_a_few_slow_answers_pass_only_beside_an_accepted_one(self):
    found = (200, {'found': True, 'rules': 'minlength: 8;'})
    for timeouts, accepted, expected in ((3, 1, 0), (4, 1, 1), (3, 0, 1)):
      answers = iter([(504, {'error': 'AI_TIMEOUT'})] * timeouts + [found] * accepted)
      code, output = self.run_check(
        FakeClient(suggest=lambda body: next(answers, (200, {'found': False, 'reason': 'NO_RULES'}))))
      self.assertEqual(code, expected, output)

  def test_fails_when_no_answer_is_accepted(self):
    code, output = self.run_check(FakeClient(suggest=(502, {'error': 'AI_INVALID_OUTPUT'})))
    self.assertEqual(code, 1)
    self.assertIn('no answer that Keynest accepts', output)

  def test_fails_when_the_server_is_missing_mislabelled_or_shows_its_address(self):
    for policy in ({}, {'aiProviders': [{'id': 'gemini'}]}, {'aiProviders': [dict(OWN, ownServer='public')]},
        {'aiProviders': [dict(OWN, needsKey=True)]}, {'aiProviders': [dict(OWN, tried=True)]},
        {'aiProviders': [dict(OWN, name='http://ollama')]}, {'aiProviders': [OWN, dict(OWN, id='custom-2')]}):
      code, output = self.run_check(FakeClient(policy=policy))
      self.assertEqual(code, 1, policy)


if __name__ == '__main__':
  unittest.main()
