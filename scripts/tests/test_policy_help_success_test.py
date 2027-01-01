import contextlib
import csv
import importlib.util
import io
import json
import tempfile
import threading
import unittest
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

spec = importlib.util.spec_from_file_location('success_test',
  Path(__file__).resolve().parents[1] / 'policy_help_success_test.py')
success_test = importlib.util.module_from_spec(spec)
spec.loader.exec_module(success_test)

KEY = 'synthetic-provider-key-1234'
PASSWORD = 'SyntheticMaster!42'
TEXTS = json.loads(success_test.TEXTS.read_text(encoding='utf-8'))['texts']


class FakeKeynest(BaseHTTPRequestHandler):
  """A Keynest API that answers the expected rules for every text but text 2, which it says it couldn't read."""
  seen = []

  def log_message(self, *args):
    pass

  def reply(self, status, body):
    raw = json.dumps(body).encode()
    self.send_response(status)
    self.send_header('Content-Type', 'application/json')
    self.send_header('Content-Length', str(len(raw)))
    self.end_headers()
    self.wfile.write(raw)

  def do_GET(self):
    FakeKeynest.seen.append(('GET', self.path, dict(self.headers), None))
    self.reply(200, {'mode': 'default', 'aiProviders': [
      {'id': 'gemini', 'name': 'Google Gemini', 'model': 'gemini-test'}, {'id': 'openai', 'name': 'OpenAI'},
      {'id': 'custom-home', 'name': 'Home', 'model': 'small', 'needsKey': False}]})

  def do_POST(self):
    body = json.loads(self.rfile.read(int(self.headers['Content-Length'])) or b'{}')
    FakeKeynest.seen.append(('POST', self.path, dict(self.headers), body))
    if self.path == '/api/v1/auth/login':
      self.reply(200, {'token': 'synthetic-bearer'} if body.get('password') == PASSWORD else {})
      if body.get('password') != PASSWORD:
        return
    elif self.path == '/api/v1/auth/logout':
      self.reply(204, {})
    elif self.path == '/api/v1/ai/rules/suggest':
      text = next(t for t in TEXTS if t['text'] == body['text'])
      if text['n'] == 2:
        self.reply(200, {'found': False, 'reason': 'UNREADABLE'})
      elif text.get('also'):
        self.reply(200, {'found': True, 'rules': text['also'][-1], 'converted': {}})
      elif text['expected'] is None:
        self.reply(200, {'found': False, 'reason': 'NO_RULES'})
      else:
        self.reply(200, {'found': True, 'rules': text['expected'], 'converted': {}})


class SuccessTestScriptTest(unittest.TestCase):
  def setUp(self):
    FakeKeynest.seen = []
    self.server = ThreadingHTTPServer(('127.0.0.1', 0), FakeKeynest)
    threading.Thread(target=self.server.serve_forever, daemon=True).start()
    self.api = f'http://127.0.0.1:{self.server.server_address[1]}/api/v1'
    self.folder = tempfile.TemporaryDirectory()

  def tearDown(self):
    self.server.shutdown()
    self.server.server_close()
    self.folder.cleanup()

  def run_script(self, *args, secrets=(PASSWORD, KEY)):
    secrets = list(secrets)
    out, err = io.StringIO(), io.StringIO()
    results = Path(self.folder.name) / 'results.csv'
    with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
      code = success_test.main(['--api', self.api, '--results', str(results), *args],
        ask=lambda prompt: 'owner@example.test', ask_secret=lambda prompt: secrets.pop(0), sleep=lambda s: None)
    return code, out.getvalue() + err.getvalue(), results

  def test_asks_for_no_key_and_sends_none_to_a_server_that_needs_none(self):
    code, output, _ = self.run_script('--provider', 'custom-home', '--only', '1', secrets=(PASSWORD,))
    self.assertEqual(code, 0, output)
    suggests = [s for s in FakeKeynest.seen if s[1] == '/api/v1/ai/rules/suggest']
    self.assertEqual(len(suggests), 1)
    self.assertNotIn('x-keynest-ai-key', {name.lower() for name in suggests[0][2]})

  def test_runs_all_twenty_through_the_server_and_counts_matches(self):
    code, output, results = self.run_script()
    self.assertEqual(code, 0)
    self.assertIn('19 of 20 match', output)
    self.assertIn('met for accuracy', output)
    suggests = [s for s in FakeKeynest.seen if s[1] == '/api/v1/ai/rules/suggest']
    self.assertEqual(len(suggests), 20)
    self.assertTrue(all(s[3] == {'providerId': 'gemini', 'text': t['text']} for s, t in zip(suggests, TEXTS)))
    self.assertTrue(all(s[2]['X-Keynest-Ai-Key'] == KEY and s[2]['Authorization'] == 'Bearer synthetic-bearer'
      for s in suggests))
    self.assertEqual(FakeKeynest.seen[-1][1], '/api/v1/auth/logout')
    rows = list(csv.DictReader(results.open(encoding='utf-8-sig')))
    self.assertEqual(len(rows), 20)
    self.assertEqual(rows[1]['outcome'], 'UNREADABLE')
    self.assertEqual(rows[12]['outcome'], 'NO_RULES')
    self.assertEqual(rows[12]['match'], 'True')
    self.assertEqual(rows[15]['match'], 'True', 'another reading fixed before the run counts as a match')

  def test_the_key_and_password_are_never_printed_saved_or_sent_anywhere_else(self):
    code, output, results = self.run_script()
    self.assertEqual(code, 0)
    for secret in (KEY, PASSWORD):
      self.assertNotIn(secret, output)
      self.assertNotIn(secret, results.read_text(encoding='utf-8'))
    for method, path, headers, body in FakeKeynest.seen:
      if path != '/api/v1/ai/rules/suggest':
        self.assertNotIn(KEY, json.dumps(headers) + json.dumps(body))

  def test_no_argument_takes_a_key_or_password(self):
    with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
      success_test.main(['--api', self.api, '--key', KEY])

  def test_a_wrong_password_stops_before_any_suggestion(self):
    code, output, _ = self.run_script(secrets=('wrong', KEY))
    self.assertEqual(code, 1)
    self.assertIn('sign-in failed', output)
    self.assertFalse([s for s in FakeKeynest.seen if s[1] == '/api/v1/ai/rules/suggest'])

  def test_only_https_addresses_unless_local(self):
    with self.assertRaises(success_test.Failure):
      success_test.check_api('http://example.com/api/v1')
    with self.assertRaises(success_test.Failure):
      success_test.check_api('https://user:pw@example.com/api/v1')
    self.assertEqual(success_test.check_api('https://example.com/api/v1/'), 'https://example.com/api/v1')

  def test_runs_any_provider_the_server_offers_and_names_the_model(self):
    code, output, _ = self.run_script('--only', '3')
    self.assertEqual(code, 0)
    self.assertIn('Provider: gemini. Model: gemini-test.', output)
    code, output, _ = self.run_script('--only', '3', '--provider', 'openai')
    self.assertEqual(code, 0)
    self.assertEqual([s[3]['providerId'] for s in FakeKeynest.seen if s[1] == '/api/v1/ai/rules/suggest'],
      ['gemini', 'openai'])
    code, output, _ = self.run_script('--only', '3', '--provider', 'anthropic')
    self.assertEqual(code, 1)
    self.assertIn("doesn't offer anthropic", output)
    with contextlib.redirect_stderr(io.StringIO()), self.assertRaises(SystemExit):
      success_test.main(['--api', self.api, '--provider', 'Bad Id'])

  def test_only_runs_the_chosen_texts(self):
    code, output, _ = self.run_script('--only', '3', '13')
    self.assertEqual(code, 0)
    self.assertIn('2 of 2 match', output)

  def test_time_typing_needs_no_server_or_key(self):
    out = io.StringIO()
    results = Path(self.folder.name) / 'typing.csv'
    with contextlib.redirect_stdout(out):
      code = success_test.main(['--time-typing', '--only', '1', '--results', str(results)],
        ask=lambda prompt: 'minlength: 15;', ask_secret=lambda prompt: self.fail('no secret is asked'))
    self.assertEqual(code, 0)
    self.assertIn('Time by hand', out.getvalue())
    self.assertFalse(FakeKeynest.seen)



class SuccessTestPagesTest(unittest.TestCase):
  """The two pages show the data file's texts and expected rules, so the script and a run by hand test the same."""
  DOCS = success_test.TEXTS.parent

  def test_the_texts_page_has_each_text_alone_in_its_own_block_and_no_answers(self):
    page = (self.DOCS / 'policy-help-success-texts.md').read_text(encoding='utf-8')
    for text in TEXTS:
      self.assertIn(f"## Text {text['n']}\n\n```text\n{text['text']}\n```\n", page)
      if text['expected']:
        self.assertNotIn(text['expected'], page)

  def test_the_answers_page_has_each_expected_rule(self):
    page = (self.DOCS / 'policy-help-success-answers.md').read_text(encoding='utf-8')
    for text in TEXTS:
      if text['expected']:
        self.assertIn(text['expected'].replace('|', '\\|'), page)
        self.assertNotIn(text['text'], page)


class SameRulesTest(unittest.TestCase):
  def test_order_of_properties_and_classes_does_not_matter(self):
    self.assertTrue(success_test.same_rules('required: upper; required: lower; minlength: 8;',
      'minlength: 8; required: lower; required: upper;'))
    self.assertTrue(success_test.same_rules('allowed: upper, lower, digit, [-;,]]; minlength: 8;',
      'minlength: 8; allowed: digit, [-;,]], lower, upper;'))

  def test_different_rules_do_not_match(self):
    self.assertFalse(success_test.same_rules('required: upper, lower; minlength: 8;',
      'required: upper; required: lower; minlength: 8;'))
    self.assertFalse(success_test.same_rules('allowed: upper, [-;,]]; minlength: 8;', 'allowed: upper, [-;]; minlength: 8;'))
    self.assertFalse(success_test.same_rules('minlength: 8;', 'minlength: 9;'))


if __name__ == '__main__':
  unittest.main()
